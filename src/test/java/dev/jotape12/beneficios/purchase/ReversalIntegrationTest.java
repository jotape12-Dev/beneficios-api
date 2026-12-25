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
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.dao.DataAccessException;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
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
    private static final UUID HR = UUID.fromString("00000000-0000-0000-0000-000000000001");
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
        registry.add("COMPRA_OTP_KEY", () -> "test-only-otp-secret-different-and-at-least-32-bytes");
        registry.add("app.wallet.lock-timeout", () -> "2s");
        registry.add("spring.datasource.hikari.maximum-pool-size", () -> "30");
    }

    @Autowired MockMvc http;
    @Autowired JwtEncoder jwtEncoder;
    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager transactionManager;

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
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM pg_class c JOIN pg_index i ON i.indexrelid = c.oid "
                + "WHERE c.relname = 'uq_lancamento_estornado_id' AND i.indisunique AND i.indpred IS NOT NULL",
                Integer.class)).isEqualTo(1);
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
        UUID establishment = createEstablishment("REFEICAO");
        long purchaseId = number(purchase(establishment, wallet, 200, "category-changed-after-purchase"), "$.lancamentoId");
        jdbc.update("UPDATE estabelecimento SET categoria = 'ALIMENTACAO' WHERE id = ?", establishment);

        reverse(establishment, purchaseId).andExpect(status().isCreated());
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
        http.perform(post("/compras/{id}/estorno", 999_999L)
                        .header("Authorization", bearer(token(UserProfile.COLABORADOR, COLLABORATOR))))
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
        reverse(UUID.randomUUID(), purchaseId)
                .andExpect(status().isForbidden())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.detail").value("Acesso negado"));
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

    @Test
    void tenConcurrentReversalsReturnOneCreatedAndNineConflicts() throws Exception {
        credit(wallet, 1_000);
        long purchaseId = number(purchase(ESTABLISHMENT, wallet, 400, "reverse-concurrency"), "$.lancamentoId");
        int requestCount = 10;
        CountDownLatch ready = new CountDownLatch(requestCount);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(requestCount);
        List<Future<Integer>> results = new ArrayList<>();
        try {
            for (int index = 0; index < requestCount; index++) {
                results.add(executor.submit(() -> {
                    ready.countDown();
                    if (!start.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("start timeout");
                    return reverse(ESTABLISHMENT, purchaseId).andReturn().getResponse().getStatus();
                }));
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            List<Integer> statuses = new ArrayList<>();
            for (Future<Integer> result : results) statuses.add(result.get(20, TimeUnit.SECONDS));
            assertThat(statuses).containsExactlyInAnyOrder(201, 409, 409, 409, 409, 409, 409, 409, 409, 409);
        } finally {
            start.countDown();
            executor.shutdownNow();
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lancamento WHERE lancamento_estornado_id = ?",
                Integer.class, purchaseId)).isEqualTo(1);
        assertThat(balance(wallet)).isEqualTo(1_000);
    }

    @Test
    void reversalReturns503WhenWalletIsHeldForShare() throws Exception {
        credit(wallet, 100);
        long purchaseId = number(purchase(ESTABLISHMENT, wallet, 20, "reversal-share-lock"), "$.lancamentoId");
        CountDownLatch acquired = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        Future<?> holder = executor.submit(() -> new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            jdbc.query("SELECT id FROM carteira WHERE id = ? FOR SHARE", result -> {
                result.next();
                acquired.countDown();
            }, wallet);
            try {
                if (!release.await(8, TimeUnit.SECONDS)) throw new IllegalStateException("release timeout");
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(exception);
            }
        }));
        try {
            assertThat(acquired.await(5, TimeUnit.SECONDS)).isTrue();
            reverse(ESTABLISHMENT, purchaseId)
                    .andExpect(status().isServiceUnavailable())
                    .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                    .andExpect(jsonPath("$.detail").value("Operação temporariamente ocupada; tente novamente."));
        } finally {
            release.countDown();
            holder.get(10, TimeUnit.SECONDS);
            executor.shutdownNow();
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lancamento WHERE lancamento_estornado_id = ?",
                Integer.class, purchaseId)).isZero();
    }

    @Test
    void postLockRecheckFindsConcurrentReversalWithoutUniqueIndex() throws Exception {
        credit(wallet, 1_000);
        long purchaseId = number(purchase(ESTABLISHMENT, wallet, 400, "reversal-recheck-lock"), "$.lancamentoId");
        jdbc.execute("DROP INDEX uq_lancamento_estornado_id");
        CountDownLatch reversalInserted = new CountDownLatch(1);
        CountDownLatch releaseHolder = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        Future<?> holder = executor.submit(() -> new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            jdbc.query("SELECT id FROM carteira WHERE id = ? FOR UPDATE", result -> { result.next(); }, wallet);
            jdbc.update("INSERT INTO lancamento (carteira_id, estabelecimento_id, tipo, valor_centavos, lancamento_estornado_id) "
                    + "VALUES (?, ?, 'ESTORNO', 400, ?)", wallet, ESTABLISHMENT, purchaseId);
            reversalInserted.countDown();
            try {
                if (!releaseHolder.await(8, TimeUnit.SECONDS)) throw new IllegalStateException("release timeout");
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(exception);
            }
        }));
        Throwable primaryFailure = null;
        try {
            assertThat(reversalInserted.await(5, TimeUnit.SECONDS)).isTrue();
            Future<MvcResult> request = executor.submit(() -> reverse(ESTABLISHMENT, purchaseId).andReturn());
            assertThat(awaitBlockedSql("FROM carteira", "FOR UPDATE")).isTrue();
            releaseHolder.countDown();
            assertThat(request.get(8, TimeUnit.SECONDS).getResponse().getStatus()).isEqualTo(409);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lancamento WHERE lancamento_estornado_id = ?",
                    Integer.class, purchaseId)).isEqualTo(1);
        } catch (Throwable failure) {
            primaryFailure = failure;
            throw failure;
        } finally {
            releaseHolder.countDown();
            try {
                holder.get(10, TimeUnit.SECONDS);
            } catch (Throwable cleanupFailure) {
                if (primaryFailure != null) primaryFailure.addSuppressed(cleanupFailure);
                else throw cleanupFailure;
            } finally {
                executor.shutdownNow();
            }
            try {
                jdbc.execute("CREATE UNIQUE INDEX IF NOT EXISTS uq_lancamento_estornado_id "
                        + "ON lancamento (lancamento_estornado_id) WHERE lancamento_estornado_id IS NOT NULL");
            } catch (Throwable indexFailure) {
                if (primaryFailure != null) primaryFailure.addSuppressed(indexFailure);
                else throw indexFailure;
            }
        }
    }

    @Test
    void concurrentPurchaseReversalAndCreditCompleteWithExactBalance() throws Exception {
        credit(wallet, 5_000);
        long purchaseToReverse = number(purchase(ESTABLISHMENT, wallet, 500, "mix-original-purchase"), "$.lancamentoId");
        String establishmentToken = bearer(token(UserProfile.ESTABELECIMENTO, ESTABLISHMENT));
        String rhToken = bearer(token(UserProfile.RH, HR));
        CountDownLatch ready = new CountDownLatch(3);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(3);
        List<Future<Integer>> results = new ArrayList<>();
        try {
            results.add(executor.submit(() -> {
                ready.countDown();
                if (!start.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("start timeout");
                return http.perform(post("/compras").header("Authorization", establishmentToken)
                        .header("Idempotency-Key", "mix-concurrent-purchase").contentType(MediaType.APPLICATION_JSON)
                        .content(purchaseBody(wallet, 1_500))).andReturn().getResponse().getStatus();
            }));
            results.add(executor.submit(() -> {
                ready.countDown();
                if (!start.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("start timeout");
                return reverse(ESTABLISHMENT, purchaseToReverse).andReturn().getResponse().getStatus();
            }));
            results.add(executor.submit(() -> {
                ready.countDown();
                if (!start.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("start timeout");
                return http.perform(post("/carteiras/{id}/creditos", wallet).header("Authorization", rhToken)
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"valorCentavos\":700}"))
                        .andReturn().getResponse().getStatus();
            }));
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            List<Integer> statuses = new ArrayList<>();
            for (Future<Integer> result : results) statuses.add(result.get(15, TimeUnit.SECONDS));
            assertThat(statuses).containsExactlyInAnyOrder(201, 201, 201);
        } finally {
            start.countDown();
            executor.shutdownNow();
        }
        assertThat(balance(wallet)).isEqualTo(4_200);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lancamento WHERE carteira_id = ? AND tipo = 'DEBITO'",
                Integer.class, wallet)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lancamento WHERE carteira_id = ? AND tipo = 'ESTORNO'",
                Integer.class, wallet)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lancamento WHERE carteira_id = ? AND tipo = 'CREDITO'",
                Integer.class, wallet)).isEqualTo(2);
    }

    private boolean awaitBlockedSql(String queryFragment, String secondFragment) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            List<String> blockedQueries = jdbc.query("SELECT query FROM pg_stat_activity WHERE pid <> pg_backend_pid() "
                            + "AND wait_event_type = 'Lock' AND query ILIKE ?",
                    (result, row) -> result.getString("query"), "%" + queryFragment + "%");
            if (blockedQueries.stream().anyMatch(query -> secondFragment == null || query.contains(secondFragment))) return true;
            Thread.sleep(20);
        }
        return false;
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
