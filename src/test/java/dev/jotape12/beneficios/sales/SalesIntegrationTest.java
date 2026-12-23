package dev.jotape12.beneficios.sales;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import dev.jotape12.beneficios.user.UserProfile;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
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
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Testcontainers
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("local")
class SalesIntegrationTest {
    private static final String ROUTE = "/estabelecimentos/me/vendas";
    private static final UUID COLLABORATOR = UUID.fromString("00000000-0000-0000-0000-000000000002");

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("DB_URL", POSTGRES::getJdbcUrl);
        registry.add("DB_USERNAME", POSTGRES::getUsername);
        registry.add("DB_PASSWORD", POSTGRES::getPassword);
        registry.add("JWT_SECRET", () -> "test-only-secret-with-at-least-48-bytes-long-for-hmac");
        registry.add("COMPRA_OTP_KEY", () -> "test-only-otp-secret-different-and-at-least-32-bytes");
    }

    @Autowired MockMvc http;
    @Autowired JwtEncoder jwtEncoder;
    @Autowired JdbcTemplate jdbc;
    @Autowired JsonMapper json;
    private UUID wallet;
    private UUID mine;
    private UUID other;

    @BeforeEach
    void createWalletAndEstablishments() {
        wallet = UUID.randomUUID();
        jdbc.update("INSERT INTO carteira (id, colaborador_id, categoria) VALUES (?, ?, 'REFEICAO')", wallet, COLLABORATOR);
        jdbc.update("INSERT INTO lancamento (carteira_id, tipo, valor_centavos) VALUES (?, 'CREDITO', 100000)", wallet);
        mine = establishment();
        other = establishment();
    }

    @Test
    void eachEstablishmentSeesOnlyItsOwnSalesEvenInTheSameWallet() throws Exception {
        long mySale = purchase(mine, 1_000);
        long otherSale = purchase(other, 2_000);

        assertThat(ids(page(mine, ""))).containsExactly(mySale);
        assertThat(ids(page(other, ""))).containsExactly(otherSale);
        assertThat(page(mine, "").path("totalElements").asLong()).isEqualTo(1);
        // Parâmetro que tente escolher outro estabelecimento é ignorado.
        String forged = "?estabelecimentoId=" + other + "&uid=" + other + "&establishmentId=" + other;
        assertThat(ids(page(mine, forged))).containsExactly(mySale);
        assertThat(page(establishment(), "").path("content")).isEmpty();
    }

    @Test
    void reversalOfAnotherEstablishmentDoesNotLeak() throws Exception {
        long mySale = purchase(mine, 1_000);
        long otherSale = purchase(other, 2_000);
        reverse(other, otherSale);

        JsonNode page = page(mine, "");
        assertThat(ids(page)).containsExactly(mySale);
        assertThat(page.at("/content/0/estornada").asBoolean()).isFalse();
    }

    @Test
    void exposesOnlyWhatHistoryAndReversalNeed() throws Exception {
        long sale = purchase(mine, 1_234);
        JsonNode before = page(mine, "").at("/content/0");
        assertThat(before.propertyNames()).containsExactlyInAnyOrder(
                "lancamentoId", "valorCentavos", "criadoEm", "estornada");
        assertThat(before.path("valorCentavos").asLong()).isEqualTo(1_234);

        // O identificador listado serve direto no estorno, que não duplica a venda na lista.
        reverse(mine, before.path("lancamentoId").asLong());
        JsonNode page = page(mine, "");
        assertThat(ids(page)).containsExactly(sale);
        assertThat(page.path("totalElements").asLong()).isEqualTo(1);
        JsonNode after = page.at("/content/0");
        assertThat(after.propertyNames()).containsExactlyInAnyOrder(
                "lancamentoId", "valorCentavos", "criadoEm", "estornada", "estornadaEm");
        assertThat(after.path("estornada").asBoolean()).isTrue();
        assertThat(page.toString()).doesNotContain(wallet.toString(), COLLABORATOR.toString(), "colaborador");
    }

    @Test
    void pendingAndDeclinedPurchasesAreNotSales() throws Exception {
        assertThat(attempt(mine, 20_000)).isEqualTo(202);
        assertThat(attempt(mine, 19_999)).isEqualTo(201);
        for (int i = 0; i < 4; i++) attempt(mine, 19_999);
        assertThat(attempt(mine, 19_999)).isEqualTo(422);

        assertThat(page(mine, "").path("totalElements").asLong()).isEqualTo(5);
    }

    @Test
    void paginatesNewestFirstWithoutRepeatingOrSkippingOnEqualTimestamps() throws Exception {
        List<Long> expected = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            expected.add(0, jdbc.queryForObject("INSERT INTO lancamento "
                    + "(carteira_id, estabelecimento_id, tipo, valor_centavos, criado_em) "
                    + "VALUES (?, ?, 'DEBITO', 100, TIMESTAMPTZ '2026-12-15 12:00:00+00') RETURNING id",
                    Long.class, wallet, mine));
        }
        long newest = purchase(mine, 300);
        expected.add(0, newest);

        List<Long> seen = new ArrayList<>();
        for (int number = 0; number < 3; number++) {
            JsonNode page = page(mine, "?size=2&page=" + number);
            assertThat(page.path("number").asInt()).isEqualTo(number);
            assertThat(page.path("size").asInt()).isEqualTo(2);
            assertThat(page.path("totalElements").asLong()).isEqualTo(6);
            assertThat(page.path("totalPages").asInt()).isEqualTo(3);
            seen.addAll(ids(page));
        }
        assertThat(seen).isEqualTo(expected);
        assertThat(page(mine, "?page=" + Integer.MAX_VALUE + "&size=100").path("content")).isEmpty();
        assertThat(page(establishment(), "").path("totalPages").asInt()).isZero();
    }

    @Test
    void rejectsInvalidPagination() throws Exception {
        for (String query : List.of("?page=-1", "?size=0", "?size=101", "?size=abc")) {
            http.perform(get(ROUTE + query).header("Authorization", bearer(UserProfile.ESTABELECIMENTO, mine)))
                    .andExpect(status().isBadRequest())
                    .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON));
        }
    }

    @Test
    void requiresAnEstablishmentSession() throws Exception {
        http.perform(get(ROUTE)).andExpect(status().isUnauthorized())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON));
        http.perform(get(ROUTE).header("Authorization", "Bearer not-a-valid.jwt.token"))
                .andExpect(status().isUnauthorized());
        // Mesmo com o uid de um estabelecimento, o perfil errado não passa.
        for (UserProfile profile : List.of(UserProfile.COLABORADOR, UserProfile.RH)) {
            http.perform(get(ROUTE).header("Authorization", bearer(profile, mine)))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.detail").value("Acesso negado"));
        }
    }

    @Test
    void openApiDescribesTheRouteWithoutCollaboratorData() throws Exception {
        JsonNode api = json.readTree(http.perform(get("/v3/api-docs")).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString());
        JsonNode operation = api.path("paths").path(ROUTE).path("get");
        assertThat(operation.path("operationId").asString()).isEqualTo("listMySales");
        assertThat(operation.path("responses").propertyNames()).contains("200", "400", "401", "403");
        assertThat(operation.path("parameters").valueStream().map(p -> p.path("name").asString()))
                .containsExactlyInAnyOrder("page", "size");
        assertThat(api.at("/components/schemas/Sale/properties").propertyNames()).containsExactlyInAnyOrder(
                "lancamentoId", "valorCentavos", "criadoEm", "estornada", "estornadaEm");
    }

    private UUID establishment() {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO app_user (id, username, password_hash, profile, enabled) "
                + "VALUES (?, ?, 'x', 'ESTABELECIMENTO', TRUE)", id, id + "@example.invalid");
        jdbc.update("INSERT INTO estabelecimento (id, categoria) VALUES (?, 'REFEICAO')", id);
        return id;
    }

    private JsonNode page(UUID establishment, String query) throws Exception {
        return json.readTree(http.perform(get(ROUTE + query)
                        .header("Authorization", bearer(UserProfile.ESTABELECIMENTO, establishment)))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
    }

    private List<Long> ids(JsonNode page) {
        return page.path("content").valueStream().map(sale -> sale.path("lancamentoId").asLong()).toList();
    }

    private long purchase(UUID establishment, long amount) throws Exception {
        return json.readTree(send(establishment, amount).andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString()).path("lancamentoId").asLong();
    }

    private int attempt(UUID establishment, long amount) throws Exception {
        return send(establishment, amount).andReturn().getResponse().getStatus();
    }

    private org.springframework.test.web.servlet.ResultActions send(UUID establishment, long amount) throws Exception {
        return http.perform(post("/compras").contentType(MediaType.APPLICATION_JSON)
                .header("Authorization", bearer(UserProfile.ESTABELECIMENTO, establishment))
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .content("{\"carteiraId\":\"" + wallet + "\",\"valorCentavos\":" + amount + "}"));
    }

    private void reverse(UUID establishment, long purchaseId) throws Exception {
        http.perform(post("/compras/{id}/estorno", purchaseId)
                .header("Authorization", bearer(UserProfile.ESTABELECIMENTO, establishment)))
                .andExpect(status().isCreated());
    }

    private String bearer(UserProfile profile, UUID uid) {
        Instant now = Instant.now();
        JwtClaimsSet claims = JwtClaimsSet.builder().issuer("beneficios-api").issuedAt(now)
                .expiresAt(now.plusSeconds(600)).subject("teste@example.invalid")
                .claim("perfil", profile.name()).claim("uid", uid.toString()).build();
        return "Bearer " + jwtEncoder.encode(JwtEncoderParameters.from(
                JwsHeader.with(MacAlgorithm.HS256).build(), claims)).getTokenValue();
    }
}
