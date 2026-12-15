package dev.jotape12.beneficios.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import dev.jotape12.beneficios.purchase.OtpCodeGenerator;
import dev.jotape12.beneficios.user.UserProfile;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.context.annotation.Import;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("local")
@Import(MutableClockConfiguration.class)
@ExtendWith(OutputCaptureExtension.class)
class OtpPurchaseIntegrationTest {
    private static final String JWT_SECRET = "test-only-secret-with-at-least-48-bytes-long-for-hmac";
    private static final String OTP_KEY = "test-only-otp-secret-different-and-at-least-32-bytes";
    private static final UUID ESTABLISHMENT = UUID.fromString("00000000-0000-0000-0000-000000000003");
    private static final UUID OTHER_ESTABLISHMENT = UUID.fromString("00000000-0000-0000-0000-000000000005");
    private UUID wallet;
    private UUID collaborator;

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("DB_URL", POSTGRES::getJdbcUrl);
        registry.add("DB_USERNAME", POSTGRES::getUsername);
        registry.add("DB_PASSWORD", POSTGRES::getPassword);
        registry.add("JWT_SECRET", () -> JWT_SECRET);
        registry.add("COMPRA_OTP_KEY", () -> OTP_KEY);
        registry.add("app.wallet.lock-timeout", () -> "2s");
        registry.add("app.compra.otp-limite-centavos", () -> "20000");
        registry.add("app.compra.otp-ttl", () -> "PT5M");
        registry.add("app.compra.otp-max-tentativas", () -> "3");
        registry.add("spring.datasource.hikari.maximum-pool-size", () -> "40");
    }

    @Autowired MockMvc http;
    @Autowired JwtEncoder jwtEncoder;
    @Autowired JdbcTemplate jdbc;
    @Autowired OtpCodeGenerator otp;
    @Autowired MutableClockConfiguration.MutableClock clock;
    @Autowired PlatformTransactionManager transactionManager;

    @BeforeEach
    void setup() {
        clock.reset();
        collaborator = createCollaborator();
        wallet = UUID.randomUUID();
        jdbc.update("INSERT INTO carteira (id, colaborador_id, categoria) VALUES (?, ?, 'REFEICAO')", wallet, collaborator);
    }

    @Test
    void limitReplayConfirmationAndLateReplayKeepOneSnapshotAndSupportReversal() throws Exception {
        credit(wallet, 50_000);
        MvcResult belowLimit = purchase(ESTABLISHMENT, "otp-limit-below", wallet, 19_999)
                .andExpect(status().isCreated()).andReturn();
        assertThat(balance(wallet)).isEqualTo(30_001);

        MvcResult pendingResponse = purchase(ESTABLISHMENT, "otp-limit-exact", wallet, 20_000)
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.compraPendenteId").isNotEmpty())
                .andExpect(jsonPath("$.expiraEm").isNotEmpty()).andReturn();
        String originalPendingBody = pendingResponse.getResponse().getContentAsString();
        UUID pendingId = UUID.fromString(com.jayway.jsonpath.JsonPath.read(originalPendingBody, "$.compraPendenteId"));
        assertThat(balance(wallet)).isEqualTo(30_001);
        assertThat(debitCount(wallet)).isEqualTo(1);

        MvcResult replayPending = purchase(ESTABLISHMENT, "otp-limit-exact", wallet, 20_000)
                .andExpect(status().isAccepted()).andReturn();
        assertThat(replayPending.getResponse().getContentAsString()).isEqualTo(originalPendingBody);
        purchase(ESTABLISHMENT, "otp-limit-exact", wallet, 20_001).andExpect(status().isConflict());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM compra_pendente WHERE id = ?", Integer.class, pendingId)).isEqualTo(1);

        Instant clockValue = clock.instant();
        Instant persistedCreatedAt = jdbc.queryForObject("SELECT criado_em FROM compra_pendente WHERE id = ?",
                (result, row) -> result.getObject(1, OffsetDateTime.class).toInstant(), pendingId);
        Instant persistedExpiresAt = jdbc.queryForObject("SELECT expira_em FROM compra_pendente WHERE id = ?",
                (result, row) -> result.getObject(1, OffsetDateTime.class).toInstant(), pendingId);
        assertThat(clockValue.getNano() % 1_000).isNotZero();
        assertThat(persistedCreatedAt.getNano() % 1_000).isZero();
        assertThat(persistedCreatedAt).isEqualTo(clockValue.truncatedTo(java.time.temporal.ChronoUnit.MICROS));
        assertThat(persistedExpiresAt.getNano() % 1_000).isZero();
        assertThat(persistedExpiresAt).isEqualTo(clockValue.plus(Duration.ofMinutes(5))
                .truncatedTo(java.time.temporal.ChronoUnit.MICROS));

        MvcResult listed = http.perform(get("/carteiras/me/confirmacoes")
                        .header("Authorization", bearer(token(UserProfile.COLABORADOR, collaborator))))
                .andExpect(status().isOk()).andExpect(jsonPath("$[0].compraPendenteId").value(pendingId.toString()))
                .andReturn();
        String code = com.jayway.jsonpath.JsonPath.read(listed.getResponse().getContentAsString(), "$[0].codigo");
        UUID persistedWallet = jdbc.queryForObject("SELECT carteira_id FROM compra_pendente WHERE id = ?", UUID.class, pendingId);
        String rederivedFromDatabase = otp.derive(pendingId, persistedWallet, persistedCreatedAt);
        assertThat(otp.derive(pendingId, wallet, clockValue)).isEqualTo(rederivedFromDatabase);
        assertThat(code).isEqualTo(rederivedFromDatabase);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.columns "
                + "WHERE table_name = 'compra_pendente' AND column_name = 'codigo'", Integer.class)).isZero();
        assertThat(listed.getResponse().getContentAsString()).doesNotContain(OTP_KEY, "refreshToken", "Bearer ");

        MvcResult confirmed = confirm(ESTABLISHMENT, pendingId, code)
                .andExpect(status().isCreated()).andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.valorCentavos").value(20_000)).andReturn();
        String original201 = confirmed.getResponse().getContentAsString();
        assertThat(balance(wallet)).isEqualTo(10_001);
        assertThat(debitCount(wallet)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT estado FROM compra_pendente WHERE id = ?", String.class, pendingId))
                .isEqualTo("CONFIRMADA");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM compra_idempotencia WHERE estabelecimento_id = ? "
                + "AND idempotency_key = ? AND status_code = 201", Integer.class, ESTABLISHMENT, "otp-limit-exact"))
                .isEqualTo(1);

        MvcResult purchaseReplay = purchase(ESTABLISHMENT, "otp-limit-exact", wallet, 20_000)
                .andExpect(status().isCreated()).andReturn();
        assertThat(purchaseReplay.getResponse().getContentAsString()).isEqualTo(original201);
        assertThat(debitCount(wallet)).isEqualTo(2);
        Number confirmedLedgerValue = com.jayway.jsonpath.JsonPath.read(original201, "$.lancamentoId");
        long confirmedLedgerId = confirmedLedgerValue.longValue();
        http.perform(post("/compras/{id}/estorno", confirmedLedgerId)
                        .header("Authorization", bearer(token(UserProfile.ESTABELECIMENTO, ESTABLISHMENT))))
                .andExpect(status().isCreated());
        assertThat(balance(wallet)).isEqualTo(30_001);
        assertThat(belowLimit.getResponse().getContentAsString()).contains("lancamentoId");
    }

    @Test
    void pendingCannotBeMarkedConfirmedWithoutItsLedgerEntry() throws Exception {
        credit(wallet, 50_000);
        UUID pendingId = pendingId(purchase(ESTABLISHMENT, "otp-ledger-check", wallet, 20_000)
                .andExpect(status().isAccepted()).andReturn());

        assertThatThrownBy(() -> jdbc.update("UPDATE compra_pendente SET estado = 'CONFIRMADA' WHERE id = ?", pendingId))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThat(jdbc.queryForObject("SELECT estado FROM compra_pendente WHERE id = ?", String.class, pendingId))
                .isEqualTo("PENDENTE");
    }

    @Test
    void wrongOtpAttemptsPersistAndThirdWrongAnswerExhaustsThePendingPurchase() throws Exception {
        credit(wallet, 30_000);
        UUID pendingId = pendingId(purchase(ESTABLISHMENT, "otp-wrong-code", wallet, 20_000)
                .andExpect(status().isAccepted()).andReturn());
        String correctCode = confirmationCode(pendingId);
        String wrongCode = correctCode.equals("999999") ? "000000" : "999999";

        for (int attempt = 1; attempt <= 3; attempt++) {
            confirm(ESTABLISHMENT, pendingId, wrongCode)
                    .andExpect(status().isUnauthorized())
                    .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                    .andExpect(jsonPath("$.detail").value("Código de confirmação inválido"));
            assertThat(jdbc.queryForObject("SELECT tentativas FROM compra_pendente WHERE id = ?", Integer.class, pendingId))
                    .isEqualTo(attempt);
        }
        assertThat(jdbc.queryForObject("SELECT estado FROM compra_pendente WHERE id = ?", String.class, pendingId))
                .isEqualTo("ESGOTADA");
        confirm(ESTABLISHMENT, pendingId, correctCode)
                .andExpect(status().isLocked())
                .andExpect(jsonPath("$.detail").value("Confirmação esgotada"));
        assertThat(debitCount(wallet)).isZero();
        assertThat(balance(wallet)).isEqualTo(30_000);
    }

    @Test
    void expiryIsPersistedAndInsufficientBalanceDoesNotConsumeAnAttempt() throws Exception {
        credit(wallet, 30_000);
        UUID pendingId = pendingId(purchase(ESTABLISHMENT, "otp-insufficient", wallet, 20_000)
                .andExpect(status().isAccepted()).andReturn());
        String code = confirmationCode(pendingId);

        purchase(ESTABLISHMENT, "spend-before-confirm", wallet, 11_000).andExpect(status().isCreated());
        confirm(ESTABLISHMENT, pendingId, code)
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.detail").value("Saldo insuficiente para confirmar a compra"));
        assertThat(jdbc.queryForObject("SELECT tentativas FROM compra_pendente WHERE id = ?", Integer.class, pendingId)).isZero();
        assertThat(jdbc.queryForObject("SELECT estado FROM compra_pendente WHERE id = ?", String.class, pendingId))
                .isEqualTo("PENDENTE");

        credit(wallet, 1_000);
        confirm(ESTABLISHMENT, pendingId, code).andExpect(status().isCreated());
        assertThat(balance(wallet)).isZero();

        credit(wallet, 20_000);
        UUID expiring = pendingId(purchase(ESTABLISHMENT, "otp-expire-target", wallet, 20_000)
                .andExpect(status().isAccepted()).andReturn());
        UUID sibling = pendingId(purchase(ESTABLISHMENT, "otp-expire-sibling", wallet, 20_000)
                .andExpect(status().isAccepted()).andReturn());
        String expiringCode = confirmationCode(expiring);
        clock.advance(Duration.ofMinutes(6));
        purchase(ESTABLISHMENT, "otp-expire-target", wallet, 20_000).andExpect(status().isConflict());
        assertThat(jdbc.queryForObject("SELECT estado FROM compra_pendente WHERE id = ?", String.class, expiring))
                .isEqualTo("PENDENTE");
        confirm(ESTABLISHMENT, expiring, expiringCode).andExpect(status().isConflict());
        assertThat(jdbc.queryForObject("SELECT estado FROM compra_pendente WHERE id = ?", String.class, expiring))
                .isEqualTo("EXPIRADA");
        assertThat(jdbc.queryForObject("SELECT estado FROM compra_pendente WHERE id = ?", String.class, sibling))
                .isEqualTo("PENDENTE");
        http.perform(get("/carteiras/me/confirmacoes")
                        .header("Authorization", bearer(token(UserProfile.COLABORADOR, collaborator))))
                .andExpect(status().isOk());
        assertThat(jdbc.queryForObject("SELECT estado FROM compra_pendente WHERE id = ?", String.class, sibling))
                .isEqualTo("EXPIRADA");
        assertThat(debitCount(wallet)).isEqualTo(2);
        purchase(ESTABLISHMENT, "otp-expire-target", wallet, 20_000).andExpect(status().isConflict());
    }

    @Test
    void pendingOwnerPrecedenceValidationAndOneTimeUseAreEnforced() throws Exception {
        credit(wallet, 50_000);
        UUID pendingId = pendingId(purchase(ESTABLISHMENT, "otp-owner", wallet, 20_000)
                .andExpect(status().isAccepted()).andReturn());
        String code = confirmationCode(pendingId);

        confirm(OTHER_ESTABLISHMENT, pendingId, code)
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail").value("Acesso negado"));
        confirm(ESTABLISHMENT, UUID.randomUUID(), code).andExpect(status().isNotFound());
        http.perform(get("/carteiras/me/confirmacoes")
                        .header("Authorization", bearer(token(UserProfile.ESTABELECIMENTO, ESTABLISHMENT))))
                .andExpect(status().isForbidden());
        http.perform(post("/compras/{id}/confirmar", pendingId)
                        .header("Authorization", bearer(token(UserProfile.COLABORADOR, collaborator)))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"codigo\":\"" + code + "\"}"))
                .andExpect(status().isForbidden());
        confirm(ESTABLISHMENT, pendingId, "12x456")
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON));
        http.perform(post("/compras/{id}/confirmar", pendingId)
                        .header("Authorization", bearer(token(UserProfile.ESTABELECIMENTO, ESTABLISHMENT)))
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isBadRequest());
        confirm(ESTABLISHMENT, pendingId, code).andExpect(status().isCreated());
        confirm(OTHER_ESTABLISHMENT, pendingId, code).andExpect(status().isForbidden());
        confirm(ESTABLISHMENT, pendingId, code).andExpect(status().isConflict());
        assertThat(debitCount(wallet)).isEqualTo(1);
    }

    @Test
    void pendingQuotaSerializesTenPostsAndCapsAtTwoPerEstablishmentAndFivePerWallet() throws Exception {
        credit(wallet, 1_000_000);
        int requests = 10;
        CountDownLatch ready = new CountDownLatch(requests);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(requests);
        List<Future<Integer>> responses = new ArrayList<>();
        try {
            for (int i = 0; i < requests; i++) {
                int number = i;
                responses.add(executor.submit(() -> {
                    ready.countDown();
                    if (!start.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("start timeout");
                    return purchase(ESTABLISHMENT, "otp-quota-same-est-" + number, wallet, 20_000)
                            .andReturn().getResponse().getStatus();
                }));
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            List<Integer> results = new ArrayList<>();
            for (Future<Integer> response : responses) results.add(response.get(20, TimeUnit.SECONDS));
            assertThat(results.stream().filter(status -> status == 202).count()).isEqualTo(2);
            assertThat(results).allMatch(status -> status == 202 || status == 409 || status == 503);
        } finally {
            start.countDown();
            executor.shutdownNow();
        }
        assertThat(pendingCount(wallet)).isEqualTo(2);
        assertThat(debitCount(wallet)).isZero();
        assertThat(balance(wallet)).isEqualTo(1_000_000);
        UUID secondWallet = createWallet(collaborator);
        credit(secondWallet, 1_000_000);
        List<UUID> establishments = List.of(ESTABLISHMENT, createEstablishment(), createEstablishment());
        int created = 0;
        for (UUID establishment : establishments) {
            for (int i = 0; i < 2; i++) {
                int status = purchase(establishment, "otp-quota-global-" + establishment + "-" + i,
                        secondWallet, 20_000).andReturn().getResponse().getStatus();
                if (status == 202) created++;
                else assertThat(status).isEqualTo(409);
            }
        }
        assertThat(created).isEqualTo(5);
        assertThat(pendingCount(secondWallet)).isEqualTo(5);
    }

    @Test
    void replayOfExistingPendingPrecedesQuotaCheckWhenBothSlotsAreFull() throws Exception {
        credit(wallet, 100_000);
        UUID firstPending = pendingId(purchase(ESTABLISHMENT, "otp-full-quota-first", wallet, 20_000)
                .andExpect(status().isAccepted()).andReturn());
        purchase(ESTABLISHMENT, "otp-full-quota-second", wallet, 20_000).andExpect(status().isAccepted());
        assertThat(pendingCount(wallet)).isEqualTo(2);

        purchase(ESTABLISHMENT, "otp-full-quota-first", wallet, 20_000).andExpect(status().isAccepted())
                .andExpect(jsonPath("$.compraPendenteId").value(firstPending.toString()));
        assertThat(pendingCount(wallet)).isEqualTo(2);
        assertThat(debitCount(wallet)).isZero();
    }

    @Test
    void tenConcurrentCorrectConfirmationsCreateExactlyOneDebit() throws Exception {
        credit(wallet, 100_000);
        UUID pendingId = pendingId(purchase(ESTABLISHMENT, "otp-confirm-race", wallet, 20_000)
                .andExpect(status().isAccepted()).andReturn());
        String code = confirmationCode(pendingId);
        int requestCount = 10;
        CountDownLatch ready = new CountDownLatch(requestCount);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(requestCount);
        List<Future<Integer>> responses = new ArrayList<>();
        try {
            for (int i = 0; i < requestCount; i++) {
                responses.add(executor.submit(() -> {
                    ready.countDown();
                    if (!start.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("start timeout");
                    return confirm(ESTABLISHMENT, pendingId, code).andReturn().getResponse().getStatus();
                }));
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            List<Integer> results = new ArrayList<>();
            for (Future<Integer> response : responses) results.add(response.get(20, TimeUnit.SECONDS));
            assertThat(results).containsExactlyInAnyOrder(201, 409, 409, 409, 409, 409, 409, 409, 409, 409);
        } finally {
            start.countDown();
            executor.shutdownNow();
        }
        assertThat(debitCount(wallet)).isEqualTo(1);
        assertThat(balance(wallet)).isEqualTo(80_000);
    }

    @Test
    void tenConcurrentWrongCodesPersistAtMostThreeAttempts() throws Exception {
        credit(wallet, 100_000);
        UUID pendingId = pendingId(purchase(ESTABLISHMENT, "otp-wrong-race", wallet, 20_000)
                .andExpect(status().isAccepted()).andReturn());
        String correctCode = confirmationCode(pendingId);
        String wrongCode = correctCode.equals("000000") ? "000001" : "000000";
        int requestCount = 10;
        CountDownLatch ready = new CountDownLatch(requestCount);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(requestCount);
        List<Future<Integer>> responses = new ArrayList<>();
        try {
            for (int i = 0; i < requestCount; i++) {
                responses.add(executor.submit(() -> {
                    ready.countDown();
                    if (!start.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("start timeout");
                    return confirm(ESTABLISHMENT, pendingId, wrongCode).andReturn().getResponse().getStatus();
                }));
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            List<Integer> results = new ArrayList<>();
            for (Future<Integer> response : responses) results.add(response.get(25, TimeUnit.SECONDS));
            assertThat(results.stream().filter(value -> value == 401).count()).isEqualTo(3);
            assertThat(results.stream().filter(value -> value == 423).count()
                    + results.stream().filter(value -> value == 503).count()).isEqualTo(7);
        } finally {
            start.countDown();
            executor.shutdownNow();
        }
        assertThat(jdbc.queryForObject("SELECT tentativas FROM compra_pendente WHERE id = ?", Integer.class, pendingId)).isEqualTo(3);
        assertThat(jdbc.queryForObject("SELECT estado FROM compra_pendente WHERE id = ?", String.class, pendingId))
                .isEqualTo("ESGOTADA");
        assertThat(debitCount(wallet)).isZero();
    }

    @Test
    void getShowsOnlyOwnUnexpiredPendingsAndTwoConcurrentGetsExpireWithoutDeadlock() throws Exception {
        credit(wallet, 100_000);
        UUID ownExpired = pendingId(purchase(ESTABLISHMENT, "otp-get-own-expired", wallet, 20_000)
                .andExpect(status().isAccepted()).andReturn());
        clock.advance(Duration.ofMinutes(6));
        UUID ownActive = pendingId(purchase(ESTABLISHMENT, "otp-get-own-active", wallet, 20_000)
                .andExpect(status().isAccepted()).andReturn());
        UUID otherCollaborator = createCollaborator();
        UUID otherWallet = createWallet(otherCollaborator);
        credit(otherWallet, 20_000);
        UUID otherPending = pendingId(purchase(ESTABLISHMENT, "otp-get-other-user", otherWallet, 20_000)
                .andExpect(status().isAccepted()).andReturn());

        MvcResult listed = http.perform(get("/carteiras/me/confirmacoes")
                        .header("Authorization", bearer(token(UserProfile.COLABORADOR, collaborator))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].compraPendenteId").value(ownActive.toString())).andReturn();
        assertThat(listed.getResponse().getContentAsString()).doesNotContain(OTP_KEY, otherPending.toString());
        assertThat(jdbc.queryForObject("SELECT estado FROM compra_pendente WHERE id = ?", String.class, ownExpired))
                .isEqualTo("EXPIRADA");
        assertThat(jdbc.queryForObject("SELECT estado FROM compra_pendente WHERE id = ?", String.class, otherPending))
                .isEqualTo("PENDENTE");
        assertThat(debitCount(wallet)).isZero();
    }

    @Test
    void twoConcurrentConfirmationGetsExpireOwnRowsWithoutDeadlock() throws Exception {
        credit(wallet, 100_000);
        UUID expiredA = pendingId(purchase(ESTABLISHMENT, "otp-get-race-a", wallet, 20_000)
                .andExpect(status().isAccepted()).andReturn());
        UUID expiredB = pendingId(purchase(ESTABLISHMENT, "otp-get-race-b", wallet, 20_000)
                .andExpect(status().isAccepted()).andReturn());
        clock.advance(Duration.ofMinutes(6));
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        List<Future<Integer>> results = new ArrayList<>();
        try {
            for (int i = 0; i < 2; i++) {
                results.add(executor.submit(() -> {
                    ready.countDown();
                    if (!start.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("start timeout");
                    return http.perform(get("/carteiras/me/confirmacoes")
                            .header("Authorization", bearer(token(UserProfile.COLABORADOR, collaborator))))
                            .andReturn().getResponse().getStatus();
                }));
            }
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            assertThat(results.stream().map(future -> {
                try { return future.get(10, TimeUnit.SECONDS); }
                catch (Exception exception) { throw new IllegalStateException(exception); }
            }).toList()).containsExactlyInAnyOrder(200, 200);
        } finally {
            start.countDown();
            executor.shutdownNow();
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM compra_pendente WHERE id IN (?, ?) AND estado = 'EXPIRADA'",
                Integer.class, expiredA, expiredB)).isEqualTo(2);
    }

    @Test
    void pendingRowLockTimeoutReturns503WithoutConsumingAnAttempt() throws Exception {
        credit(wallet, 50_000);
        UUID pendingId = pendingId(purchase(ESTABLISHMENT, "otp-row-timeout", wallet, 20_000)
                .andExpect(status().isAccepted()).andReturn());
        String code = confirmationCode(pendingId);
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<?> holder = executor.submit(() -> new TransactionTemplate(transactionManager).execute(status -> {
                jdbc.query("SELECT id FROM compra_pendente WHERE id = ? FOR UPDATE", result -> {
                    result.next();
                    locked.countDown();
                    await(release);
                    return null;
                }, pendingId);
                return null;
            }));
            assertThat(locked.await(5, TimeUnit.SECONDS)).isTrue();
            confirm(ESTABLISHMENT, pendingId, code).andExpect(status().isServiceUnavailable());
            assertThat(jdbc.queryForObject("SELECT tentativas FROM compra_pendente WHERE id = ?", Integer.class, pendingId))
                    .isZero();
            release.countDown();
            holder.get(5, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void otpCodesAndBearerTokensNeverAppearInLogsOrToString(CapturedOutput output) throws Exception {
        MvcResult login = http.perform(post("/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"estabelecimento.demo@example.invalid\",\"password\":\"password\"}"))
                .andExpect(status().isOk()).andReturn();
        String loginBody = login.getResponse().getContentAsString();
        String accessToken = com.jayway.jsonpath.JsonPath.read(loginBody, "$.accessToken");
        String refreshToken = com.jayway.jsonpath.JsonPath.read(loginBody, "$.refreshToken");
        String establishmentAuthorization = bearer(accessToken);

        credit(wallet, 50_000);
        UUID pendingId = pendingId(purchaseWithAuthorization(establishmentAuthorization,
                "otp-no-log", wallet, 20_000)
                .andExpect(status().isAccepted()).andReturn());
        String collaboratorToken = token(UserProfile.COLABORADOR, collaborator);
        String code = confirmationCode(pendingId, bearer(collaboratorToken));

        confirmWithAuthorization(establishmentAuthorization, pendingId, code).andExpect(status().isCreated());

        assertThat(output.getAll()).doesNotContain(code, accessToken, refreshToken, collaboratorToken, OTP_KEY);
        assertThat(new dev.jotape12.beneficios.purchase.ConfirmationView(pendingId, ESTABLISHMENT,
                "REFEICAO", 20_000, code, clock.instant().plus(Duration.ofMinutes(5))).toString())
                .doesNotContain(code);
        assertThat(new dev.jotape12.beneficios.purchase.ConfirmPurchaseRequest(code).toString())
                .doesNotContain(code);
    }

    @Test
    void confirmationWaitsForWalletLockAndOnlySucceedsAfterItIsReleased() throws Exception {
        credit(wallet, 50_000);
        UUID pendingId = pendingId(purchase(ESTABLISHMENT, "otp-wallet-row-lock", wallet, 20_000)
                .andExpect(status().isAccepted()).andReturn());
        String code = confirmationCode(pendingId);
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<?> holder = executor.submit(() -> new TransactionTemplate(transactionManager).execute(status -> {
                jdbc.query("SELECT id FROM carteira WHERE id = ? FOR UPDATE", result -> {
                    result.next();
                    locked.countDown();
                    await(release);
                    return null;
                }, wallet);
                return null;
            }));
            assertThat(locked.await(5, TimeUnit.SECONDS)).isTrue();
            confirm(ESTABLISHMENT, pendingId, code).andExpect(status().isServiceUnavailable());
            assertThat(debitCount(wallet)).isZero();
            assertThat(jdbc.queryForObject("SELECT estado FROM compra_pendente WHERE id = ?", String.class, pendingId))
                    .isEqualTo("PENDENTE");
            release.countDown();
            holder.get(5, TimeUnit.SECONDS);
            confirm(ESTABLISHMENT, pendingId, code).andExpect(status().isCreated());
            assertThat(debitCount(wallet)).isEqualTo(1);
        } finally {
            release.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void confirmationGetTableLockTimeoutReturns503() throws Exception {
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<?> holder = executor.submit(() -> new TransactionTemplate(transactionManager).execute(status -> {
                jdbc.execute("LOCK TABLE compra_pendente IN ACCESS EXCLUSIVE MODE");
                locked.countDown();
                await(release);
                return null;
            }));
            assertThat(locked.await(5, TimeUnit.SECONDS)).isTrue();
            http.perform(get("/carteiras/me/confirmacoes")
                            .header("Authorization", bearer(token(UserProfile.COLABORADOR, collaborator))))
                    .andExpect(status().isServiceUnavailable());
            release.countDown();
            holder.get(5, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void confirmationGetSkipsAExpiredRowLockedByAnotherTransaction() throws Exception {
        credit(wallet, 50_000);
        UUID pendingId = pendingId(purchase(ESTABLISHMENT, "otp-get-skip-locked", wallet, 20_000)
                .andExpect(status().isAccepted()).andReturn());
        clock.advance(Duration.ofMinutes(6));
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<?> holder = executor.submit(() -> new TransactionTemplate(transactionManager).execute(status -> {
                jdbc.query("SELECT id FROM compra_pendente WHERE id = ? FOR UPDATE", result -> {
                    result.next();
                    locked.countDown();
                    await(release);
                    return null;
                }, pendingId);
                return null;
            }));
            assertThat(locked.await(5, TimeUnit.SECONDS)).isTrue();
            http.perform(get("/carteiras/me/confirmacoes")
                            .header("Authorization", bearer(token(UserProfile.COLABORADOR, collaborator))))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(0));
            assertThat(jdbc.queryForObject("SELECT estado FROM compra_pendente WHERE id = ?", String.class, pendingId))
                    .isEqualTo("PENDENTE");
            release.countDown();
            holder.get(5, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void confirmationPendingReplayAndNewPurchaseCanRaceWithoutDeadlockOrDuplicateDebit() throws Exception {
        credit(wallet, 50_000);
        UUID pendingId = pendingId(purchase(ESTABLISHMENT, "otp-mixed-race", wallet, 20_000)
                .andExpect(status().isAccepted()).andReturn());
        String code = confirmationCode(pendingId);
        UUID unrelatedEstablishment = createEstablishment();
        CountDownLatch ready = new CountDownLatch(3);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(3);
        try {
            Future<Integer> confirmation = executor.submit(() -> {
                ready.countDown();
                if (!start.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("start timeout");
                return confirm(ESTABLISHMENT, pendingId, code).andReturn().getResponse().getStatus();
            });
            Future<Integer> replay = executor.submit(() -> {
                ready.countDown();
                if (!start.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("start timeout");
                return purchase(ESTABLISHMENT, "otp-mixed-race", wallet, 20_000).andReturn().getResponse().getStatus();
            });
            Future<Integer> unrelatedPurchase = executor.submit(() -> {
                ready.countDown();
                if (!start.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("start timeout");
                return purchase(unrelatedEstablishment, "otp-mixed-new", wallet, 1_000)
                        .andReturn().getResponse().getStatus();
            });
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            assertThat(confirmation.get(15, TimeUnit.SECONDS)).isEqualTo(201);
            assertThat(replay.get(15, TimeUnit.SECONDS)).isIn(201, 202);
            assertThat(unrelatedPurchase.get(15, TimeUnit.SECONDS)).isEqualTo(201);
        } finally {
            start.countDown();
            executor.shutdownNow();
        }
        assertThat(debitCount(wallet)).isEqualTo(2);
        assertThat(balance(wallet)).isEqualTo(29_000);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM compra_idempotencia WHERE estabelecimento_id = ? "
                + "AND idempotency_key = ? AND status_code = 201", Integer.class, ESTABLISHMENT, "otp-mixed-race"))
                .isEqualTo(1);
    }

    private org.springframework.test.web.servlet.ResultActions purchase(UUID establishment, String key,
            UUID targetWallet, long amount) throws Exception {
        return purchaseWithAuthorization(bearer(token(UserProfile.ESTABELECIMENTO, establishment)),
                key, targetWallet, amount);
    }

    private org.springframework.test.web.servlet.ResultActions purchaseWithAuthorization(String authorization, String key,
            UUID targetWallet, long amount) throws Exception {
        return http.perform(post("/compras").header("Authorization", authorization)
                .header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON)
                .content("{\"carteiraId\":\"" + targetWallet + "\",\"valorCentavos\":" + amount + "}"));
    }

    private org.springframework.test.web.servlet.ResultActions confirm(UUID establishment, UUID pendingId, String code)
            throws Exception {
        return confirmWithAuthorization(bearer(token(UserProfile.ESTABELECIMENTO, establishment)), pendingId, code);
    }

    private org.springframework.test.web.servlet.ResultActions confirmWithAuthorization(String authorization,
            UUID pendingId, String code) throws Exception {
        return http.perform(post("/compras/{id}/confirmar", pendingId).header("Authorization", authorization)
                .contentType(MediaType.APPLICATION_JSON).content("{\"codigo\":\"" + code + "\"}"));
    }

    private UUID pendingId(MvcResult result) throws Exception {
        return UUID.fromString(com.jayway.jsonpath.JsonPath.read(result.getResponse().getContentAsString(), "$.compraPendenteId"));
    }

    private String confirmationCode(UUID pendingId) throws Exception {
        return confirmationCode(pendingId, bearer(token(UserProfile.COLABORADOR, collaborator)));
    }

    private String confirmationCode(UUID pendingId, String authorization) throws Exception {
        MvcResult response = http.perform(get("/carteiras/me/confirmacoes")
                        .header("Authorization", authorization))
                .andExpect(status().isOk()).andReturn();
        List<String> codes = com.jayway.jsonpath.JsonPath.read(response.getResponse().getContentAsString(),
                "$[?(@.compraPendenteId=='" + pendingId + "')].codigo");
        return codes.get(0);
    }

    private void credit(UUID targetWallet, long amount) {
        jdbc.update("INSERT INTO lancamento (carteira_id, tipo, valor_centavos) VALUES (?, 'CREDITO', ?)", targetWallet, amount);
    }

    private int debitCount(UUID targetWallet) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM lancamento WHERE carteira_id = ? AND tipo = 'DEBITO'",
                Integer.class, targetWallet);
    }

    private long balance(UUID targetWallet) {
        return jdbc.queryForObject("SELECT COALESCE(SUM(CASE WHEN tipo IN ('CREDITO','ESTORNO') "
                + "THEN valor_centavos ELSE -valor_centavos END),0) FROM lancamento WHERE carteira_id = ?",
                Long.class, targetWallet);
    }

    private int pendingCount(UUID targetWallet) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM compra_pendente WHERE carteira_id = ? "
                + "AND estado <> 'CONFIRMADA'", Integer.class, targetWallet);
    }

    private UUID createWallet(UUID collaborator) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO carteira (id, colaborador_id, categoria) VALUES (?, ?, 'REFEICAO')", id, collaborator);
        return id;
    }

    private UUID createCollaborator() {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO app_user (id, username, password_hash, profile, enabled) "
                + "VALUES (?, ?, 'x', 'COLABORADOR', TRUE)", id, id + "@example.invalid");
        return id;
    }

    private UUID createEstablishment() {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO app_user (id, username, password_hash, profile, enabled) "
                + "VALUES (?, ?, 'x', 'ESTABELECIMENTO', TRUE)", id, id + "@example.invalid");
        jdbc.update("INSERT INTO estabelecimento (id, categoria) VALUES (?, 'REFEICAO')", id);
        return id;
    }

    private String token(UserProfile profile, UUID uid) {
        Instant now = Instant.now();
        JwtClaimsSet claims = JwtClaimsSet.builder().issuer("beneficios-api").subject("otp-test@example.invalid")
                .issuedAt(now).expiresAt(now.plusSeconds(600)).claim("perfil", profile.name()).claim("uid", uid.toString()).build();
        return jwtEncoder.encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(), claims)).getTokenValue();
    }

    private String bearer(String token) { return "Bearer " + token; }

    private void await(CountDownLatch latch) {
        try {
            if (!latch.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("release timeout");
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(exception);
        }
    }
}
