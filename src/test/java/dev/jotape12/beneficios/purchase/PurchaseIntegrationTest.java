package dev.jotape12.beneficios.purchase;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import dev.jotape12.beneficios.user.UserProfile;
import java.time.Instant;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.UUID;
import java.util.ArrayList;
import java.util.List;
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
import java.util.concurrent.Callable;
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
    private static final UUID SECOND_ESTABLISHMENT = UUID.fromString("00000000-0000-0000-0000-000000000005");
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
    @Autowired PurchaseService purchaseService;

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

        String equivalentFormattedBody = "{ \"valorCentavos\" : 6500, \"carteiraId\" : \"" + wallet + "\" }";
        var replay = http.perform(post("/compras").header("Authorization", bearer(token))
                        .header("Idempotency-Key", "e3-same-key").contentType(MediaType.APPLICATION_JSON)
                        .content(equivalentFormattedBody))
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
                .andExpect(status().isConflict()).andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.status").value(409))
                .andExpect(jsonPath("$.detail").value("Idempotency-Key já foi usada com outra requisição"));
        http.perform(post("/compras").header("Authorization", bearer(token)).header("Idempotency-Key", "e3-conflict")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"carteiraId\":\"" + wallet + "\",\"valorCentavos\":999999}"))
                .andExpect(status().isConflict()).andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.status").value(409))
                .andExpect(jsonPath("$.detail").value("Idempotency-Key já foi usada com outra requisição"));
        UUID incompatibleWallet = UUID.randomUUID();
        jdbc.update("INSERT INTO carteira (id, colaborador_id, categoria) VALUES (?, ?, 'ALIMENTACAO')", incompatibleWallet, COLLABORATOR);
        credit(incompatibleWallet, 100);
        http.perform(post("/compras").header("Authorization", bearer(token)).header("Idempotency-Key", "e3-conflict")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"carteiraId\":\"" + incompatibleWallet + "\",\"valorCentavos\":1}"))
                .andExpect(status().isConflict()).andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.status").value(409))
                .andExpect(jsonPath("$.detail").value("Idempotency-Key já foi usada com outra requisição"));
    }

    @Test
    void invalidIdempotencyKeysAndAmountsAreProblemDetails() throws Exception {
        String token = token(UserProfile.ESTABELECIMENTO, ESTABLISHMENT);
        http.perform(post("/compras").header("Authorization", bearer(token)).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"carteiraId\":\"" + wallet + "\",\"valorCentavos\":1}"))
                .andExpect(status().isBadRequest()).andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.detail").value("Idempotency-Key deve conter de 1 a 128 caracteres não brancos"));
        http.perform(post("/compras").header("Authorization", bearer(token)).header("Idempotency-Key", "   ")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"carteiraId\":\"" + wallet + "\",\"valorCentavos\":1}"))
                .andExpect(status().isBadRequest()).andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.detail").value("Idempotency-Key deve conter de 1 a 128 caracteres não brancos"));
        http.perform(post("/compras").header("Authorization", bearer(token)).header("Idempotency-Key", "x".repeat(129))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"carteiraId\":\"" + wallet + "\",\"valorCentavos\":1}"))
                .andExpect(status().isBadRequest()).andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.detail").value("Idempotency-Key deve conter de 1 a 128 caracteres não brancos"));
        http.perform(post("/compras").header("Authorization", bearer(token)).header("Idempotency-Key", "invalid-amount")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"carteiraId\":\"" + wallet + "\",\"valorCentavos\":1.5}"))
                .andExpect(status().isBadRequest()).andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.detail").value("A requisição não pôde ser processada."));
        http.perform(post("/compras").header("Authorization", bearer(token)).header("Idempotency-Key", "broken-json")
                        .contentType(MediaType.APPLICATION_JSON).content("{bad"))
                .andExpect(status().isBadRequest()).andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.detail").value("A requisição não pôde ser processada."));
        http.perform(post("/compras").header("Authorization", bearer(token)).header("Idempotency-Key", "bad-uuid")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"carteiraId\":\"not-a-uuid\",\"valorCentavos\":1}"))
                .andExpect(status().isBadRequest()).andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.detail").value("A requisição não pôde ser processada."));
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
                .andExpect(status().isNotFound()).andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.detail").value("Estabelecimento não encontrado"));
        assertThat(balance(wallet)).isEqualTo(10);
        assertThat(debitCount(wallet)).isZero();
    }

    @Test
    void purchaseRequiresEstablishmentRoleAndAuthentication() throws Exception {
        String body = "{\"carteiraId\":\"" + wallet + "\",\"valorCentavos\":1}";
        http.perform(post("/compras").header("Idempotency-Key", "auth-test").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isUnauthorized())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.detail").value("Autenticação necessária"));
        http.perform(post("/compras").header("Authorization", bearer(token(UserProfile.RH, UUID.randomUUID())))
                        .header("Idempotency-Key", "auth-test").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isForbidden())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.detail").value("Acesso negado"));
        http.perform(post("/compras").header("Authorization", bearer(token(UserProfile.COLABORADOR, COLLABORATOR)))
                        .header("Idempotency-Key", "auth-test").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isForbidden())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.detail").value("Acesso negado"));
    }

    @Test
    void failedBalanceCheckDoesNotConsumeKey() throws Exception {
        credit(wallet, 50);
        String token = token(UserProfile.ESTABELECIMENTO, ESTABLISHMENT);
        String body = "{\"carteiraId\":\"" + wallet + "\",\"valorCentavos\":100}";
        http.perform(post("/compras").header("Authorization", bearer(token)).header("Idempotency-Key", "retry-after-credit")
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.detail").value("Compra incompatível com a categoria ou saldo disponível"));
        credit(wallet, 50);
        http.perform(post("/compras").header("Authorization", bearer(token)).header("Idempotency-Key", "retry-after-credit")
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isCreated());
    }

    @Test
    void overflowingPostgresNumericBalanceIsRejectedExactly() {
        credit(wallet, Long.MAX_VALUE);
        credit(wallet, 1);
        assertThatThrownBy(() -> purchaseService.purchase(ESTABLISHMENT, "overflowing-balance",
                new PurchaseRequest(wallet, 1L))).isInstanceOf(ArithmeticException.class);
        assertThat(debitCount(wallet)).isZero();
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
                .andExpect(status().isUnprocessableEntity()).andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.detail").value("Compra incompatível com a categoria ou saldo disponível"));
        credit(wallet, 1000);
        http.perform(post("/compras").header("Authorization", bearer(token(UserProfile.ESTABELECIMENTO, SECOND_ESTABLISHMENT)))
                        .header("Idempotency-Key", "reverse-category").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"carteiraId\":\"" + wallet + "\",\"valorCentavos\":1}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.detail").value("Compra incompatível com a categoria ou saldo disponível"));
        UUID previouslyMissing = UUID.randomUUID();
        String missingBody = "{\"carteiraId\":\"" + previouslyMissing + "\",\"valorCentavos\":1}";
        http.perform(post("/compras").header("Authorization", bearer(token)).header("Idempotency-Key", "missing-wallet")
                        .contentType(MediaType.APPLICATION_JSON).content(missingBody))
                .andExpect(status().isNotFound()).andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.status").value(404)).andExpect(jsonPath("$.detail").value("Carteira não encontrada"));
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
        UUID secondWallet = UUID.randomUUID();
        jdbc.update("INSERT INTO carteira (id, colaborador_id, categoria) VALUES (?, ?, 'ALIMENTACAO')", secondWallet, COLLABORATOR);
        credit(wallet, 100);
        credit(secondWallet, 100);
        for (UUID establishment : new UUID[] {ESTABLISHMENT, SECOND_ESTABLISHMENT}) {
            UUID purchaseWallet = establishment.equals(ESTABLISHMENT) ? wallet : secondWallet;
            String body = "{\"carteiraId\":\"" + purchaseWallet + "\",\"valorCentavos\":100}";
            http.perform(post("/compras").header("Authorization", bearer(token(UserProfile.ESTABELECIMENTO, establishment)))
                            .header("Idempotency-Key", "same-key-different-establishment")
                            .contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(status().isCreated());
        }
        assertThat(debitCount(wallet)).isEqualTo(1);
        assertThat(debitCount(secondWallet)).isEqualTo(1);
    }

    @Test
    void concurrentSameKeyAndBodyReturnsOneSharedSnapshot() throws Exception {
        int requestCount = 12;
        credit(wallet, 1000);
        String token = token(UserProfile.ESTABELECIMENTO, ESTABLISHMENT);
        String body = "{\"carteiraId\":\"" + wallet + "\",\"valorCentavos\":100}";
        CountDownLatch ready = new CountDownLatch(requestCount);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(requestCount);
        List<Future<org.springframework.test.web.servlet.MvcResult>> results = new ArrayList<>();
        try {
            for (int index = 0; index < requestCount; index++) {
                results.add(executor.submit(() -> {
                    ready.countDown();
                    if (!start.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("start timeout");
                    return http.perform(post("/compras").header("Authorization", bearer(token))
                            .header("Idempotency-Key", "concurrent-same-key")
                            .contentType(MediaType.APPLICATION_JSON).content(body)).andReturn();
                }));
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            String snapshot = null;
            for (Future<org.springframework.test.web.servlet.MvcResult> result : results) {
                var response = result.get(15, TimeUnit.SECONDS).getResponse();
                assertThat(response.getStatus()).isEqualTo(201);
                if (snapshot == null) snapshot = response.getContentAsString();
                else assertThat(response.getContentAsString()).isEqualTo(snapshot);
            }
        } finally {
            start.countDown();
            executor.shutdownNow();
        }
        assertThat(debitCount(wallet)).isEqualTo(1);
    }

    @Test
    void concurrentSameKeyWithDifferentBodiesProducesOneSuccessAndOneConflict() throws Exception {
        credit(wallet, 1000);
        String token = token(UserProfile.ESTABELECIMENTO, ESTABLISHMENT);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        List<Future<org.springframework.test.web.servlet.MvcResult>> results = new ArrayList<>();
        try {
            for (long amount : new long[] {100, 200}) {
                String body = "{\"carteiraId\":\"" + wallet + "\",\"valorCentavos\":" + amount + "}";
                results.add(executor.submit(() -> {
                    ready.countDown();
                    if (!start.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("start timeout");
                    return http.perform(post("/compras").header("Authorization", bearer(token))
                            .header("Idempotency-Key", "concurrent-conflict-key")
                            .contentType(MediaType.APPLICATION_JSON).content(body)).andReturn();
                }));
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            List<Integer> statuses = new ArrayList<>();
            for (Future<org.springframework.test.web.servlet.MvcResult> result : results) {
                statuses.add(result.get(15, TimeUnit.SECONDS).getResponse().getStatus());
            }
            assertThat(statuses).containsExactlyInAnyOrder(201, 409);
        } finally {
            start.countDown();
            executor.shutdownNow();
        }
        assertThat(debitCount(wallet)).isEqualTo(1);
    }

    @Test
    void twentyConcurrentPurchasesWithBalanceForFiveYieldFiveSuccessesAndNoNegativeBalance() throws Exception {
        int requestCount = 20;
        credit(wallet, 500);
        String token = token(UserProfile.ESTABELECIMENTO, ESTABLISHMENT);
        CountDownLatch ready = new CountDownLatch(requestCount);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(requestCount);
        List<Future<org.springframework.test.web.servlet.MvcResult>> results = new ArrayList<>();
        try {
            for (int index = 0; index < requestCount; index++) {
                int requestNumber = index;
                results.add(executor.submit(() -> {
                    ready.countDown();
                    if (!start.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("start timeout");
                    return http.perform(post("/compras").header("Authorization", bearer(token))
                            .header("Idempotency-Key", "limited-balance-" + requestNumber)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"carteiraId\":\"" + wallet + "\",\"valorCentavos\":100}")).andReturn();
                }));
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            int created = 0;
            int rejected = 0;
            for (Future<org.springframework.test.web.servlet.MvcResult> result : results) {
                int responseStatus = result.get(20, TimeUnit.SECONDS).getResponse().getStatus();
                if (responseStatus == 201) created++;
                else if (responseStatus == 422) rejected++;
                else throw new AssertionError("unexpected HTTP status: " + responseStatus);
                assertThat(balance(wallet)).isGreaterThanOrEqualTo(0);
            }
            assertThat(created).isEqualTo(5);
            assertThat(rejected).isEqualTo(15);
        } finally {
            start.countDown();
            executor.shutdownNow();
        }
        assertThat(debitCount(wallet)).isEqualTo(5);
        assertThat(balance(wallet)).isZero();
    }

    @Test
    void sameKeyOnDifferentWalletsOfSameEstablishmentConflictsAndLeavesLoserIntact() throws Exception {
        UUID otherWallet = UUID.randomUUID();
        jdbc.update("INSERT INTO carteira (id, colaborador_id, categoria) VALUES (?, ?, 'REFEICAO')", otherWallet, COLLABORATOR);
        credit(wallet, 100);
        credit(otherWallet, 100);
        String token = token(UserProfile.ESTABELECIMENTO, ESTABLISHMENT);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        List<Future<org.springframework.test.web.servlet.MvcResult>> results = new ArrayList<>();
        try {
            for (UUID requestedWallet : new UUID[] {wallet, otherWallet}) {
                results.add(executor.submit(() -> {
                    ready.countDown();
                    if (!start.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("start timeout");
                    return http.perform(post("/compras").header("Authorization", bearer(token))
                            .header("Idempotency-Key", "same-key-different-wallet")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"carteiraId\":\"" + requestedWallet + "\",\"valorCentavos\":100}")).andReturn();
                }));
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            List<org.springframework.test.web.servlet.MvcResult> responses = new ArrayList<>();
            for (Future<org.springframework.test.web.servlet.MvcResult> result : results) {
                responses.add(result.get(15, TimeUnit.SECONDS));
            }
            assertThat(responses.stream().map(result -> result.getResponse().getStatus()).toList())
                    .containsExactlyInAnyOrder(201, 409);
            org.springframework.test.web.servlet.MvcResult successful = responses.stream()
                    .filter(result -> result.getResponse().getStatus() == 201).findFirst().orElseThrow();
            String successfulSnapshot = successful.getResponse().getContentAsString();
            if (successfulSnapshot.contains(wallet.toString())) {
                assertThat(balance(wallet)).isZero();
                assertThat(balance(otherWallet)).isEqualTo(100);
            } else {
                assertThat(successfulSnapshot).contains(otherWallet.toString());
                assertThat(balance(otherWallet)).isZero();
                assertThat(balance(wallet)).isEqualTo(100);
            }
        } finally {
            start.countDown();
            executor.shutdownNow();
        }
        assertThat(debitCount(wallet) + debitCount(otherWallet)).isEqualTo(1);
        assertThat(balance(wallet) + balance(otherWallet)).isEqualTo(100);
    }

    @Test
    void v5IdempotencyConstraintsRestoreLedgerForeignKeyAndRejectBlankKeys() throws Exception {
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM pg_constraint "
                + "WHERE conrelid = 'compra_idempotencia'::regclass AND confrelid = 'lancamento'::regclass",
                Integer.class)).isEqualTo(1);
        Long unreferencedLedgerId = jdbc.queryForObject("INSERT INTO lancamento (carteira_id, tipo, valor_centavos) "
                + "VALUES (?, 'CREDITO', 10) RETURNING id", Long.class, wallet);
        assertThatThrownBy(() -> jdbc.update("INSERT INTO compra_idempotencia "
                + "(estabelecimento_id,idempotency_key,hash_sha256,status_code,response_body,lancamento_id) "
                + "VALUES (?, ' ', ?, 201, '{}', ?)", ESTABLISHMENT, "0".repeat(64), unreferencedLedgerId))
                .isInstanceOf(DataAccessException.class)
                .satisfies(failure -> assertThat(deepestMessage(failure)).contains("chk_compra_idempotencia_key_not_blank"));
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
                    .andExpect(status().isServiceUnavailable())
                    .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                    .andExpect(jsonPath("$.detail").value("Operação temporariamente ocupada; tente novamente."));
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
                    .andExpect(status().isServiceUnavailable())
                    .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                    .andExpect(jsonPath("$.detail").value("Operação temporariamente ocupada; tente novamente."));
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
        CountDownLatch releaseT1 = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        Future<?> holder = executor.submit(() -> new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            jdbc.query("SELECT id FROM carteira WHERE id = ? FOR UPDATE", result -> { result.next(); }, wallet);
            jdbc.update("INSERT INTO lancamento (carteira_id, estabelecimento_id, tipo, valor_centavos) "
                    + "VALUES (?, ?, 'DEBITO', 100)", wallet, ESTABLISHMENT);
            debitInserted.countDown();
            try {
                if (!releaseT1.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("release timeout");
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(exception);
            }
        }));
        Future<org.springframework.test.web.servlet.MvcResult> purchase = null;
        try {
            assertThat(debitInserted.await(5, TimeUnit.SECONDS)).isTrue();
            purchase = executor.submit(() -> http.perform(post("/compras").header("Authorization", bearer(token))
                    .header("Idempotency-Key", "read-after-lock").contentType(MediaType.APPLICATION_JSON)
                    .content("{\"carteiraId\":\"" + wallet + "\",\"valorCentavos\":100}")).andReturn());
            String waitingQuery = awaitBlockedPurchaseQuery(purchase);
            assertThat(waitingQuery).isNotNull().contains("FROM carteira").contains("FOR UPDATE");
            releaseT1.countDown();
            var response = purchase.get(5, TimeUnit.SECONDS).getResponse();
            assertThat(response.getStatus()).isEqualTo(422);
            assertThat(response.getContentType()).contains(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
            assertThat(response.getContentAsString()).contains("Compra incompatível com a categoria ou saldo disponível");
        } finally {
            releaseT1.countDown();
            holder.get(5, TimeUnit.SECONDS);
            executor.shutdownNow();
        }
        assertThat(balance(wallet)).isZero();
        assertThat(debitCount(wallet)).isEqualTo(1);
    }

    private String awaitBlockedPurchaseQuery(Future<?> request) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline && !request.isDone()) {
            String query = jdbc.query("SELECT query FROM pg_stat_activity WHERE pid <> pg_backend_pid() "
                            + "AND wait_event_type = 'Lock' AND (query ILIKE '%FROM carteira%' "
                            + "OR query ILIKE '%INSERT INTO lancamento%') ORDER BY query_start DESC LIMIT 1",
                    result -> result.next() ? result.getString("query") : null);
            if (query != null) return query;
            Thread.sleep(20);
        }
        return null;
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

    private String deepestMessage(Throwable failure) {
        Throwable root = failure;
        while (root.getCause() != null) root = root.getCause();
        return root.getMessage();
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
