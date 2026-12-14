package dev.jotape12.beneficios.purchase;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import dev.jotape12.beneficios.user.UserProfile;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.dao.DataAccessException;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("local")
class ReversalIntegrationTest {
    private static final String SECRET = "test-only-secret-with-at-least-48-bytes-long-for-hmac";
    private static final UUID ESTABLISHMENT = UUID.fromString("00000000-0000-0000-0000-000000000003");
    private static final UUID MARKET_ESTABLISHMENT = UUID.fromString("00000000-0000-0000-0000-000000000005");
    private static final UUID COLLABORATOR = UUID.fromString("00000000-0000-0000-0000-000000000002");
    private UUID wallet;

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry registry) {
        registry.add("DB_URL", POSTGRES::getJdbcUrl);
        registry.add("DB_USERNAME", POSTGRES::getUsername);
        registry.add("DB_PASSWORD", POSTGRES::getPassword);
        registry.add("JWT_SECRET", () -> SECRET);
        registry.add("app.wallet.lock-timeout", () -> "2s");
        registry.add("spring.datasource.hikari.maximum-pool-size", () -> "30");
    }

    @Autowired MockMvc http;
    @Autowired JwtEncoder jwtEncoder;
    @Autowired JdbcTemplate jdbc;

    @BeforeEach
    void createTestWallet() {
        wallet = UUID.randomUUID();
        jdbc.update("INSERT INTO carteira (id, colaborador_id, categoria) VALUES (?, ?, 'REFEICAO')", wallet, COLLABORATOR);
    }

    @Test
    void successfulReversalRestoresBalanceAndAppearsInStatement() throws Exception {
        credit(wallet, 10_000);
        MvcResult purchase = purchase(ESTABLISHMENT, wallet, 3_000, "reverse-happy-path");
        long purchaseId = number(purchase, "$.lancamentoId");

        MvcResult reversal = reverse(ESTABLISHMENT, purchaseId)
                .andExpect(status().isCreated())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.compraId").value(purchaseId))
                .andExpect(jsonPath("$.valorCentavos").value(3_000))
                .andReturn();
        long reversalId = number(reversal, "$.estornoId");

        assertThat(balance(wallet)).isEqualTo(10_000);
        assertThat(ledgerType(purchaseId)).isEqualTo("DEBITO");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lancamento WHERE lancamento_estornado_id = ?",
                Integer.class, purchaseId)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM pg_class c JOIN pg_index i ON i.indexrelid = c.oid "
                + "WHERE c.relname = 'uq_lancamento_estornado_id' AND i.indisunique AND i.indpred IS NOT NULL",
                Integer.class)).isEqualTo(1);

        http.perform(get("/carteiras/me/extrato").header("Authorization", bearer(token(UserProfile.COLABORADOR, COLLABORATOR))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content[0].id").value(reversalId))
                .andExpect(jsonPath("$.content[0].tipo").value("ESTORNO"))
                .andExpect(jsonPath("$.content[0].lancamentoEstornadoId").value(purchaseId));

        assertThatThrownBy(() -> jdbc.update("INSERT INTO lancamento "
                + "(carteira_id, estabelecimento_id, tipo, valor_centavos, lancamento_estornado_id) "
                + "VALUES (?, ?, 'ESTORNO', 3000, ?)", wallet, ESTABLISHMENT, purchaseId))
                .isInstanceOf(DataAccessException.class)
                .satisfies(failure -> assertThat(deepestMessage(failure)).contains("uq_lancamento_estornado_id"));
    }

    @Test
    void sequentialDuplicateReversalReturns409AndKeepsOneLedgerEntry() throws Exception {
        credit(wallet, 1_000);
        long purchaseId = number(purchase(ESTABLISHMENT, wallet, 400, "reverse-twice"), "$.lancamentoId");
        reverse(ESTABLISHMENT, purchaseId).andExpect(status().isCreated());

        for (int attempt = 0; attempt < 2; attempt++) {
            reverse(ESTABLISHMENT, purchaseId)
                    .andExpect(status().isConflict())
                    .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                    .andExpect(jsonPath("$.status").value(409))
                    .andExpect(jsonPath("$.detail").value("Compra já estornada"));
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lancamento WHERE lancamento_estornado_id = ?",
                Integer.class, purchaseId)).isEqualTo(1);
        assertThat(balance(wallet)).isEqualTo(1_000);
    }

    @Test
    void reversalLeavesPurchaseIdempotencySnapshotUntouchedAndAllowsLaterPurchase() throws Exception {
        credit(wallet, 10_000);
        String requestBody = purchaseBody(wallet, 3_000);
        MvcResult original = purchase(ESTABLISHMENT, "purchase-replay-after-reversal", requestBody);
        long purchaseId = number(original, "$.lancamentoId");
        String snapshot = original.getResponse().getContentAsString();
        String savedSnapshot = jdbc.queryForObject("SELECT response_body FROM compra_idempotencia "
                + "WHERE estabelecimento_id = ? AND idempotency_key = ?", String.class,
                ESTABLISHMENT, "purchase-replay-after-reversal");

        reverse(ESTABLISHMENT, purchaseId).andExpect(status().isCreated());
        MvcResult replay = purchase(ESTABLISHMENT, "purchase-replay-after-reversal", requestBody);
        assertThat(replay.getResponse().getStatus()).isEqualTo(201);
        assertThat(replay.getResponse().getContentAsString()).isEqualTo(snapshot);
        assertThat(jdbc.queryForObject("SELECT response_body FROM compra_idempotencia "
                + "WHERE estabelecimento_id = ? AND idempotency_key = ?", String.class,
                ESTABLISHMENT, "purchase-replay-after-reversal")).isEqualTo(savedSnapshot);
        assertThat(debitCount(wallet)).isEqualTo(1);
        assertThat(balance(wallet)).isEqualTo(10_000);

        MvcResult laterPurchase = purchase(ESTABLISHMENT, wallet, 3_000, "new-purchase-after-reversal");
        assertThat(laterPurchase.getResponse().getStatus()).isEqualTo(201);
        assertThat(balance(wallet)).isEqualTo(7_000);
        assertThat(debitCount(wallet)).isEqualTo(2);
    }

    @Test
    void reversalDoesNotRevalidateCurrentEstablishmentCategory() throws Exception {
        credit(wallet, 500);
        long purchaseId = number(purchase(ESTABLISHMENT, wallet, 200, "category-changed-after-purchase"), "$.lancamentoId");
        jdbc.update("UPDATE estabelecimento SET categoria = 'ALIMENTACAO' WHERE id = ?", ESTABLISHMENT);

        reverse(ESTABLISHMENT, purchaseId).andExpect(status().isCreated());
        assertThat(balance(wallet)).isEqualTo(500);
    }

    @Test
    void reversalEnforcesAuthenticationAndPrecedenceWithoutLeakingOwnership() throws Exception {
        http.perform(post("/compras/{id}/estorno", 999_999L))
                .andExpect(status().isUnauthorized())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.detail").value("Autenticação necessária"));
        http.perform(post("/compras/{id}/estorno", 999_999L)
                        .header("Authorization", bearer(token(UserProfile.RH, UUID.randomUUID()))))
                .andExpect(status().isForbidden())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.detail").value("Acesso negado"));
        http.perform(post("/compras/{id}/estorno", "not-a-long")
                        .header("Authorization", bearer(token(UserProfile.ESTABELECIMENTO, ESTABLISHMENT))))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON));
        reverse(ESTABLISHMENT, 999_999L)
                .andExpect(status().isNotFound())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.detail").value("Compra não encontrada"));

        long creditId = insertLedger(wallet, null, "CREDITO", 100);
        reverse(ESTABLISHMENT, creditId)
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.detail").value("Somente lançamentos de compra podem ser estornados"));

        credit(wallet, 1_000);
        long purchaseId = number(purchase(ESTABLISHMENT, wallet, 250, "ownership-order"), "$.lancamentoId");
        UUID sameCategoryEstablishment = createEstablishment("REFEICAO");
        reverse(sameCategoryEstablishment, purchaseId)
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail").value("Acesso negado"));
        reverse(MARKET_ESTABLISHMENT, purchaseId)
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail").value("Acesso negado"));

        reverse(ESTABLISHMENT, purchaseId).andExpect(status().isCreated());
        reverse(MARKET_ESTABLISHMENT, purchaseId)
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail").value("Acesso negado"));
        long reversalId = jdbc.queryForObject("SELECT id FROM lancamento WHERE lancamento_estornado_id = ?", Long.class, purchaseId);
        reverse(ESTABLISHMENT, reversalId)
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.detail").value("Somente lançamentos de compra podem ser estornados"));
        reverse(ESTABLISHMENT, purchaseId)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value("Compra já estornada"));
    }

    private MvcResult purchase(UUID establishmentId, UUID walletId, long amount, String key) throws Exception {
        return purchase(establishmentId, key, purchaseBody(walletId, amount));
    }

    private MvcResult purchase(UUID establishmentId, String key, String body) throws Exception {
        return http.perform(post("/compras").header("Authorization", bearer(token(UserProfile.ESTABELECIMENTO, establishmentId)))
                        .header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isCreated()).andReturn();
    }

    private org.springframework.test.web.servlet.ResultActions reverse(UUID establishmentId, long purchaseId) throws Exception {
        return http.perform(post("/compras/{id}/estorno", purchaseId)
                .header("Authorization", bearer(token(UserProfile.ESTABELECIMENTO, establishmentId))));
    }

    private String purchaseBody(UUID walletId, long amount) {
        return "{\"carteiraId\":\"" + walletId + "\",\"valorCentavos\":" + amount + "}";
    }

    private long number(MvcResult result, String jsonPath) throws Exception {
        Number value = com.jayway.jsonpath.JsonPath.read(result.getResponse().getContentAsString(), jsonPath);
        return value.longValue();
    }

    private void credit(UUID walletId, long amount) {
        jdbc.update("INSERT INTO lancamento (carteira_id, tipo, valor_centavos) VALUES (?, 'CREDITO', ?)", walletId, amount);
    }

    private long insertLedger(UUID walletId, UUID establishmentId, String type, long amount) {
        return jdbc.queryForObject("INSERT INTO lancamento (carteira_id, estabelecimento_id, tipo, valor_centavos) "
                + "VALUES (?, ?, ?, ?) RETURNING id", Long.class, walletId, establishmentId, type, amount);
    }

    private long balance(UUID walletId) {
        return jdbc.queryForObject("SELECT COALESCE(SUM(CASE WHEN tipo IN ('CREDITO','ESTORNO') "
                + "THEN valor_centavos ELSE -valor_centavos END), 0) FROM lancamento WHERE carteira_id = ?",
                Long.class, walletId);
    }

    private int debitCount(UUID walletId) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM lancamento WHERE carteira_id = ? AND tipo = 'DEBITO'",
                Integer.class, walletId);
    }

    private String ledgerType(long id) {
        return jdbc.queryForObject("SELECT tipo FROM lancamento WHERE id = ?", String.class, id);
    }

    private UUID createEstablishment(String category) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO app_user (id, username, password_hash, profile, enabled) "
                + "VALUES (?, ?, 'x', 'ESTABELECIMENTO', TRUE)", id, id + "@example.invalid");
        jdbc.update("INSERT INTO estabelecimento (id, categoria) VALUES (?, ?)", id, category);
        return id;
    }

    private String token(UserProfile profile, UUID uid) {
        Instant now = Instant.now();
        JwtClaimsSet claims = JwtClaimsSet.builder().issuer("beneficios-api").subject("integration-test@example.invalid")
                .issuedAt(now).expiresAt(now.plusSeconds(600)).claim("perfil", profile.name()).claim("uid", uid.toString()).build();
        return jwtEncoder.encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(), claims)).getTokenValue();
    }

    private String bearer(String token) { return "Bearer " + token; }

    private String deepestMessage(Throwable failure) {
        Throwable root = failure;
        while (root.getCause() != null) root = root.getCause();
        return root.getMessage();
    }
}
