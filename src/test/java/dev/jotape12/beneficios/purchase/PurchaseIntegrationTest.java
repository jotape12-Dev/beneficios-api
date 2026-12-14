package dev.jotape12.beneficios.purchase;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import dev.jotape12.beneficios.user.UserProfile;
import java.time.Instant;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.dao.DataAccessException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("local")
class PurchaseIntegrationTest {
    private static final String SECRET = "test-only-secret-with-at-least-48-bytes-long-for-hmac";
    private static final UUID ESTABLISHMENT = UUID.fromString("00000000-0000-0000-0000-000000000003");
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
    void purchaseDebitsExactBalanceAndReplayReturnsImmutableSnapshot() throws Exception {
        credit(wallet, 10_000);
        String token = token(UserProfile.ESTABELECIMENTO, ESTABLISHMENT);
        String firstBody = "{\"carteiraId\":\"" + wallet + "\",\"valorCentavos\":3500}";
        String finalBody = "{\"carteiraId\":\"" + wallet + "\",\"valorCentavos\":6500}";

        http.perform(post("/compras").header("Authorization", bearer(token))
                        .header("Idempotency-Key", "e3-first-purchase").contentType(MediaType.APPLICATION_JSON).content(firstBody))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.carteiraId").value(wallet.toString()))
                .andExpect(jsonPath("$.valorCentavos").value(3500));
        var finalPurchase = http.perform(post("/compras").header("Authorization", bearer(token))
                        .header("Idempotency-Key", "e3-same-key").contentType(MediaType.APPLICATION_JSON).content(finalBody))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.lancamentoId").isNumber())
                .andExpect(jsonPath("$.valorCentavos").value(6500)).andReturn();
        String snapshot = finalPurchase.getResponse().getContentAsString();
        assertThat(balance(wallet)).isZero();

        var replay = http.perform(post("/compras").header("Authorization", bearer(token))
                        .header("Idempotency-Key", "e3-same-key").contentType(MediaType.APPLICATION_JSON).content(finalBody))
                .andExpect(status().isCreated()).andReturn();
        assertThat(replay.getResponse().getContentAsString()).isEqualTo(snapshot);
        assertThat(debitCount(wallet)).isEqualTo(2);
        credit(wallet, 500);
        var laterReplay = http.perform(post("/compras").header("Authorization", bearer(token))
                        .header("Idempotency-Key", "e3-same-key").contentType(MediaType.APPLICATION_JSON).content(finalBody))
                .andExpect(status().isCreated()).andReturn();
        assertThat(laterReplay.getResponse().getContentAsString()).isEqualTo(snapshot);
        assertThat(balance(wallet)).isEqualTo(500);
        assertThat(debitCount(wallet)).isEqualTo(2);
        assertThatThrownBy(() -> jdbc.update("UPDATE compra_idempotencia SET response_body = '{}' "
                + "WHERE estabelecimento_id = ? AND idempotency_key = ?", ESTABLISHMENT, "e3-same-key"))
                .isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> jdbc.update("DELETE FROM compra_idempotencia "
                + "WHERE estabelecimento_id = ? AND idempotency_key = ?", ESTABLISHMENT, "e3-same-key"))
                .isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> jdbc.execute("TRUNCATE TABLE compra_idempotencia"))
                .isInstanceOf(DataAccessException.class);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM compra_idempotencia "
                + "WHERE estabelecimento_id = ? AND idempotency_key = ?", Integer.class, ESTABLISHMENT, "e3-same-key"))
                .isEqualTo(1);
    }

    @Test
    void changedRequestUnderSameKeyConflictsBeforeWalletValidation() throws Exception {
        credit(wallet, 100);
        String token = token(UserProfile.ESTABELECIMENTO, ESTABLISHMENT);
        http.perform(post("/compras").header("Authorization", bearer(token)).header("Idempotency-Key", "e3-conflict")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"carteiraId\":\"" + wallet + "\",\"valorCentavos\":50}"))
                .andExpect(status().isCreated());
        http.perform(post("/compras").header("Authorization", bearer(token)).header("Idempotency-Key", "e3-conflict")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"carteiraId\":\"" + wallet + "\",\"valorCentavos\":25}"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.status").value(409));
        http.perform(post("/compras").header("Authorization", bearer(token)).header("Idempotency-Key", "e3-conflict")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"carteiraId\":\"" + wallet + "\",\"valorCentavos\":999999}"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.status").value(409));
        UUID incompatibleWallet = UUID.randomUUID();
        jdbc.update("INSERT INTO carteira (id, colaborador_id, categoria) VALUES (?, ?, 'ALIMENTACAO')", incompatibleWallet, COLLABORATOR);
        credit(incompatibleWallet, 100);
        http.perform(post("/compras").header("Authorization", bearer(token)).header("Idempotency-Key", "e3-conflict")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"carteiraId\":\"" + incompatibleWallet + "\",\"valorCentavos\":1}"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.status").value(409));
    }

    @Test
    void invalidIdempotencyKeysAndAmountsAreProblemDetails() throws Exception {
        String token = token(UserProfile.ESTABELECIMENTO, ESTABLISHMENT);
        http.perform(post("/compras").header("Authorization", bearer(token)).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"carteiraId\":\"" + wallet + "\",\"valorCentavos\":1}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.status").value(400));
        http.perform(post("/compras").header("Authorization", bearer(token)).header("Idempotency-Key", "   ")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"carteiraId\":\"" + wallet + "\",\"valorCentavos\":1}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.status").value(400));
        http.perform(post("/compras").header("Authorization", bearer(token)).header("Idempotency-Key", "x".repeat(129))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"carteiraId\":\"" + wallet + "\",\"valorCentavos\":1}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.status").value(400));
        http.perform(post("/compras").header("Authorization", bearer(token)).header("Idempotency-Key", "invalid-amount")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"carteiraId\":\"" + wallet + "\",\"valorCentavos\":1.5}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.status").value(400));
    }

    @Test
    void invalidRequestDoesNotConsumeIdempotencyKey() throws Exception {
        String token = token(UserProfile.ESTABELECIMENTO, ESTABLISHMENT);
        String key = "invalid-then-valid";
        http.perform(post("/compras").header("Authorization", bearer(token)).header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"carteiraId\":\"" + wallet + "\",\"valorCentavos\":0}"))
                .andExpect(status().isBadRequest());
        credit(wallet, 1);
        http.perform(post("/compras").header("Authorization", bearer(token)).header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"carteiraId\":\"" + wallet + "\",\"valorCentavos\":1}"))
                .andExpect(status().isCreated());
    }

    @Test
    void unknownEstablishmentUidReturnsNotFoundWithoutForeignKeyLeak() throws Exception {
        UUID unknownEstablishment = UUID.randomUUID();
        credit(wallet, 10);
        http.perform(post("/compras").header("Authorization", bearer(token(UserProfile.ESTABELECIMENTO, unknownEstablishment)))
                        .header("Idempotency-Key", "unknown-establishment").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"carteiraId\":\"" + wallet + "\",\"valorCentavos\":1}"))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.detail").value("Estabelecimento não encontrado"));
        assertThat(balance(wallet)).isEqualTo(10);
        assertThat(debitCount(wallet)).isZero();
    }

    @Test
    void purchaseRequiresEstablishmentRoleAndAuthentication() throws Exception {
        String body = "{\"carteiraId\":\"" + wallet + "\",\"valorCentavos\":1}";
        http.perform(post("/compras").header("Idempotency-Key", "auth-test").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isUnauthorized());
        http.perform(post("/compras").header("Authorization", bearer(token(UserProfile.RH, UUID.randomUUID())))
                        .header("Idempotency-Key", "auth-test").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isForbidden());
        http.perform(post("/compras").header("Authorization", bearer(token(UserProfile.COLABORADOR, COLLABORATOR)))
                        .header("Idempotency-Key", "auth-test").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isForbidden());
    }

    @Test
    void failedBalanceCheckDoesNotConsumeKey() throws Exception {
        credit(wallet, 50);
        String token = token(UserProfile.ESTABELECIMENTO, ESTABLISHMENT);
        String body = "{\"carteiraId\":\"" + wallet + "\",\"valorCentavos\":100}";
        http.perform(post("/compras").header("Authorization", bearer(token)).header("Idempotency-Key", "retry-after-credit")
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isUnprocessableEntity());
        credit(wallet, 50);
        http.perform(post("/compras").header("Authorization", bearer(token)).header("Idempotency-Key", "retry-after-credit")
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isCreated());
    }


    @Test
    void categoryMismatchAndMissingWalletHaveExpectedStatuses() throws Exception {
        String token = token(UserProfile.ESTABELECIMENTO, ESTABLISHMENT);
        UUID foodWallet = UUID.randomUUID();
        jdbc.update("INSERT INTO carteira (id, colaborador_id, categoria) VALUES (?, ?, 'ALIMENTACAO')", foodWallet, COLLABORATOR);
        credit(foodWallet, 1000);
        http.perform(post("/compras").header("Authorization", bearer(token)).header("Idempotency-Key", "wrong-category")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"carteiraId\":\"" + foodWallet + "\",\"valorCentavos\":1}"))
                .andExpect(status().isUnprocessableEntity()).andExpect(jsonPath("$.detail").value(
                        "Compra incompatível com a categoria ou saldo disponível"));
        UUID foodEstablishment = UUID.randomUUID();
        jdbc.update("INSERT INTO app_user (id, username, password_hash, profile, enabled) VALUES (?, ?, 'x', 'ESTABELECIMENTO', TRUE)",
                foodEstablishment, foodEstablishment + "@example.invalid");
        jdbc.update("INSERT INTO estabelecimento (id, categoria) VALUES (?, 'ALIMENTACAO')", foodEstablishment);
        credit(wallet, 1000);
        http.perform(post("/compras").header("Authorization", bearer(token(UserProfile.ESTABELECIMENTO, foodEstablishment)))
                        .header("Idempotency-Key", "reverse-category").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"carteiraId\":\"" + wallet + "\",\"valorCentavos\":1}"))
                .andExpect(status().isUnprocessableEntity());
        UUID previouslyMissing = UUID.randomUUID();
        String missingBody = "{\"carteiraId\":\"" + previouslyMissing + "\",\"valorCentavos\":1}";
        http.perform(post("/compras").header("Authorization", bearer(token)).header("Idempotency-Key", "missing-wallet")
                        .contentType(MediaType.APPLICATION_JSON).content(missingBody))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.status").value(404));
        jdbc.update("INSERT INTO carteira (id, colaborador_id, categoria) VALUES (?, ?, 'REFEICAO')", previouslyMissing, COLLABORATOR);
        credit(previouslyMissing, 1);
        http.perform(post("/compras").header("Authorization", bearer(token)).header("Idempotency-Key", "missing-wallet")
                        .contentType(MediaType.APPLICATION_JSON).content(missingBody))
                .andExpect(status().isCreated());
    }

    @Test
    void keyLength128SucceedsAndZeroNullAndDecimalAmountsAreRejected() throws Exception {
        credit(wallet, 5);
        String token = token(UserProfile.ESTABELECIMENTO, ESTABLISHMENT);
        http.perform(post("/compras").header("Authorization", bearer(token)).header("Idempotency-Key", "k".repeat(128))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"carteiraId\":\"" + wallet + "\",\"valorCentavos\":5}"))
                .andExpect(status().isCreated());
        for (String amount : new String[] {"0", "-1", "null", "1.1", "\"1\"", "9223372036854775808"}) {
            http.perform(post("/compras").header("Authorization", bearer(token)).header("Idempotency-Key", "bad-" + amount)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"carteiraId\":\"" + wallet + "\",\"valorCentavos\":" + amount + "}"))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.status").value(400));
        }
    }

    @Test
    void sameKeyIsIndependentBetweenEstablishments() throws Exception {
        UUID secondEstablishment = UUID.randomUUID();
        jdbc.update("INSERT INTO app_user (id, username, password_hash, profile, enabled) VALUES (?, ?, 'x', 'ESTABELECIMENTO', TRUE)",
                secondEstablishment, secondEstablishment + "@example.invalid");
        jdbc.update("INSERT INTO estabelecimento (id, categoria) VALUES (?, 'REFEICAO')", secondEstablishment);
        credit(wallet, 200);
        String body = "{\"carteiraId\":\"" + wallet + "\",\"valorCentavos\":100}";
        for (UUID establishment : new UUID[] {ESTABLISHMENT, secondEstablishment}) {
            http.perform(post("/compras").header("Authorization", bearer(token(UserProfile.ESTABELECIMENTO, establishment)))
                            .header("Idempotency-Key", "same-key-different-establishment")
                            .contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(status().isCreated());
        }
        assertThat(debitCount(wallet)).isEqualTo(2);
    }

    @Test
    void advisoryTransactionLockBlocksSameEstablishmentAndKey() throws Exception {
        String key = "held-advisory-lock";
        CountDownLatch acquired = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        Future<?> holder = executor.submit(() -> new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            jdbc.query("SELECT pg_advisory_xact_lock(?)", result -> {
                result.next();
                acquired.countDown();
            }, advisoryKey(ESTABLISHMENT, key));
            try {
                if (!release.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("release timeout");
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(exception);
            }
        }));
        try {
            assertThat(acquired.await(5, TimeUnit.SECONDS)).isTrue();
            String token = token(UserProfile.ESTABELECIMENTO, ESTABLISHMENT);
            credit(wallet, 10);
            http.perform(post("/compras").header("Authorization", bearer(token)).header("Idempotency-Key", key)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"carteiraId\":\"" + wallet + "\",\"valorCentavos\":1}"))
                    .andExpect(status().isServiceUnavailable());
        } finally {
            release.countDown();
            holder.get(6, TimeUnit.SECONDS);
            executor.shutdownNow();
        }
        assertThat(debitCount(wallet)).isZero();
    }


    @Test
    void purchaseTimesOutWhileWalletIsHeldForShare() throws Exception {
        String token = token(UserProfile.ESTABELECIMENTO, ESTABLISHMENT);
        credit(wallet, 10);
        CountDownLatch acquired = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        Future<?> holder = executor.submit(() -> new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            jdbc.query("SELECT id FROM carteira WHERE id = ? FOR SHARE", result -> {
                result.next();
                acquired.countDown();
            }, wallet);
            try {
                if (!release.await(6, TimeUnit.SECONDS)) throw new IllegalStateException("release timeout");
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(exception);
            }
        }));
        try {
            assertThat(acquired.await(5, TimeUnit.SECONDS)).isTrue();
            http.perform(post("/compras").header("Authorization", bearer(token)).header("Idempotency-Key", "share-lock")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"carteiraId\":\"" + wallet + "\",\"valorCentavos\":1}"))
                    .andExpect(status().isServiceUnavailable());
        } finally {
            release.countDown();
            holder.get(7, TimeUnit.SECONDS);
            executor.shutdownNow();
        }
        assertThat(debitCount(wallet)).isZero();
    }

    @Test
    void purchaseReadsBalanceAfterWaitingForWalletUpdateLock() throws Exception {
        String token = token(UserProfile.ESTABELECIMENTO, ESTABLISHMENT);
        credit(wallet, 100);
        CountDownLatch debitInserted = new CountDownLatch(1);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        Future<?> holder = executor.submit(() -> new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            jdbc.query("SELECT id FROM carteira WHERE id = ? FOR UPDATE", result -> { result.next(); }, wallet);
            jdbc.update("INSERT INTO lancamento (carteira_id, estabelecimento_id, tipo, valor_centavos) "
                    + "VALUES (?, ?, 'DEBITO', 100)", wallet, ESTABLISHMENT);
            debitInserted.countDown();
            try {
                Thread.sleep(300);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(exception);
            }
        }));
        try {
            assertThat(debitInserted.await(5, TimeUnit.SECONDS)).isTrue();
            http.perform(post("/compras").header("Authorization", bearer(token)).header("Idempotency-Key", "read-after-lock")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"carteiraId\":\"" + wallet + "\",\"valorCentavos\":100}"))
                    .andExpect(status().isUnprocessableEntity());
            holder.get(5, TimeUnit.SECONDS);
        } finally {
            executor.shutdownNow();
        }
        assertThat(balance(wallet)).isZero();
        assertThat(debitCount(wallet)).isEqualTo(1);
    }

    private static long advisoryKey(UUID establishment, String key) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest((establishment + "|" + key).getBytes(StandardCharsets.UTF_8));
            return ByteBuffer.wrap(digest, 0, Long.BYTES).getLong();
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }

    private void credit(UUID wallet, long amount) {
        jdbc.update("INSERT INTO lancamento (carteira_id, tipo, valor_centavos) VALUES (?, 'CREDITO', ?)", wallet, amount);
    }

    private long balance(UUID wallet) {
        return jdbc.queryForObject("SELECT COALESCE(SUM(CASE WHEN tipo IN ('CREDITO','ESTORNO') THEN valor_centavos "
                + "ELSE -valor_centavos END),0) FROM lancamento WHERE carteira_id=?", Long.class, wallet);
    }

    private long debitCount(UUID wallet) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM lancamento WHERE carteira_id=? AND tipo='DEBITO'", Long.class, wallet);
    }

    private String token(UserProfile profile, UUID uid) {
        Instant now = Instant.now();
        var claims = JwtClaimsSet.builder().issuer("beneficios-api").subject("integration-test@example.invalid")
                .issuedAt(now).expiresAt(now.plusSeconds(600)).claim("perfil", profile.name()).claim("uid", uid.toString()).build();
        return jwtEncoder.encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(), claims)).getTokenValue();
    }

    private String bearer(String token) { return "Bearer " + token; }
}
