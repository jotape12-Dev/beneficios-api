package dev.jotape12.beneficios.purchase;

import static org.assertj.core.api.Assertions.assertThat;

import dev.jotape12.beneficios.user.UserProfile;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("local")
class PurchaseContractTest {
    private static final String SECRET = "test-only-secret-with-at-least-48-bytes-long-for-hmac";
    private static final UUID ESTABLISHMENT = UUID.fromString("00000000-0000-0000-0000-000000000003");
    private static final UUID COLLABORATOR = UUID.fromString("00000000-0000-0000-0000-000000000002");

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry registry) {
        registry.add("DB_URL", POSTGRES::getJdbcUrl);
        registry.add("DB_USERNAME", POSTGRES::getUsername);
        registry.add("DB_PASSWORD", POSTGRES::getPassword);
        registry.add("JWT_SECRET", () -> SECRET);
        registry.add("app.wallet.lock-timeout", () -> "5s");
        registry.add("spring.datasource.hikari.maximum-pool-size", () -> "20");
    }

    @LocalServerPort
    int port;

    @Autowired
    JwtEncoder jwtEncoder;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    JsonMapper jsonMapper;

    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    private UUID wallet;

    @BeforeEach
    void createTestWallet() {
        wallet = UUID.randomUUID();
        jdbc.update("INSERT INTO carteira (id, colaborador_id, categoria) VALUES (?, ?, 'REFEICAO')",
                wallet, COLLABORATOR);
    }

    @Test
    void replayWithEquivalentReorderedAndReformattedJsonReturnsSameSnapshot() throws Exception {
        credit(wallet, 10_000);
        String token = token(UserProfile.ESTABELECIMENTO, ESTABLISHMENT);
        String key = "contract-canonical-" + UUID.randomUUID();

        String originalJson = "{\"carteiraId\":\"" + wallet + "\",\"valorCentavos\":2500}";
        HttpResponse<String> first = postPurchase(token, key, originalJson);
        assertThat(first.statusCode()).isEqualTo(201);
        String snapshot = first.body();

        String reversedMultilineJson = "{\n  \"valorCentavos\" : 2500 ,\n\t\"carteiraId\" : \"" + wallet + "\"\n}";
        HttpResponse<String> replayReversed = postPurchase(token, key, reversedMultilineJson);
        assertThat(replayReversed.statusCode()).isEqualTo(201);
        assertThat(replayReversed.body()).isEqualTo(snapshot);
        assertThat(debitCount(wallet)).isEqualTo(1);
        assertThat(balance(wallet)).isEqualTo(7_500);

        credit(wallet, 500);
        String compactReversedJson = "  {\"valorCentavos\":2500,\"carteiraId\":\"" + wallet + "\"}  ";
        HttpResponse<String> replayAfterBalanceChange = postPurchase(token, key, compactReversedJson);
        assertThat(replayAfterBalanceChange.statusCode()).isEqualTo(201);
        assertThat(replayAfterBalanceChange.body()).isEqualTo(snapshot);
        assertThat(debitCount(wallet)).isEqualTo(1);
        assertThat(balance(wallet)).isEqualTo(8_000);
    }

    @Test
    void concurrentIdempotencyRaceWithSameBodyDebitsOnceAndSharesSnapshot() throws Exception {
        int concurrency = 10;
        credit(wallet, 10_000);
        String token = token(UserProfile.ESTABELECIMENTO, ESTABLISHMENT);
        String key = "contract-race-same-" + UUID.randomUUID();
        String body = "{\"carteiraId\":\"" + wallet + "\",\"valorCentavos\":300}";

        CountDownLatch ready = new CountDownLatch(concurrency);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(concurrency);
        List<Future<HttpResponse<String>>> futures = new ArrayList<>();
        try {
            for (int i = 0; i < concurrency; i++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    if (!start.await(10, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("start latch timeout");
                    }
                    return postPurchase(token, key, body);
                }));
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();

            String snapshot = null;
            for (Future<HttpResponse<String>> future : futures) {
                HttpResponse<String> response = future.get(15, TimeUnit.SECONDS);
                assertThat(response.statusCode()).isNotEqualTo(500);
                assertThat(response.statusCode()).isEqualTo(201);
                if (snapshot == null) {
                    snapshot = response.body();
                } else {
                    assertThat(response.body()).isEqualTo(snapshot);
                }
            }
        } finally {
            start.countDown();
            pool.shutdownNow();
        }

        assertThat(debitCount(wallet)).isEqualTo(1);
        assertThat(balance(wallet)).isEqualTo(9_700);
        assertThat(idempotencyRowCount(ESTABLISHMENT, key)).isEqualTo(1);
    }

    @Test
    void concurrentIdempotencyRaceWithDifferentBodiesReturnsOne201AndOne409() throws Exception {
        credit(wallet, 10_000);
        String token = token(UserProfile.ESTABELECIMENTO, ESTABLISHMENT);
        String key = "contract-race-conflict-" + UUID.randomUUID();

        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        List<Future<HttpResponse<String>>> futures = new ArrayList<>();
        try {
            for (long amount : new long[] {100L, 250L}) {
                String body = "{\"carteiraId\":\"" + wallet + "\",\"valorCentavos\":" + amount + "}";
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    if (!start.await(10, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("start latch timeout");
                    }
                    return postPurchase(token, key, body);
                }));
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();

            List<Integer> statuses = new ArrayList<>();
            HttpResponse<String> conflictResponse = null;
            for (Future<HttpResponse<String>> future : futures) {
                HttpResponse<String> response = future.get(15, TimeUnit.SECONDS);
                assertThat(response.statusCode()).isNotEqualTo(500);
                statuses.add(response.statusCode());
                if (response.statusCode() == 409) {
                    conflictResponse = response;
                }
            }
            assertThat(statuses).containsExactlyInAnyOrder(201, 409);
            assertThat(conflictResponse).isNotNull();
            assertSanitizedProblemDetail(conflictResponse, 409);
        } finally {
            start.countDown();
            pool.shutdownNow();
        }

        assertThat(debitCount(wallet)).isEqualTo(1);
        assertThat(idempotencyRowCount(ESTABLISHMENT, key)).isEqualTo(1);
    }

    @Test
    void purchaseErrorsReturnProblemJsonUtf8WithSanitizedDetail() throws Exception {
        credit(wallet, 500);
        String estToken = token(UserProfile.ESTABELECIMENTO, ESTABLISHMENT);
        String validBody = "{\"carteiraId\":\"" + wallet + "\",\"valorCentavos\":100}";

        // 400: broken JSON
        assertSanitizedProblemDetail(
                postPurchase(estToken, "err-broken-json-" + UUID.randomUUID(), "{broken-json-payload"),
                400, "broken-json-payload");

        // 400: non-UUID carteiraId
        assertSanitizedProblemDetail(
                postPurchase(estToken, "err-bad-uuid-" + UUID.randomUUID(),
                        "{\"carteiraId\":\"not-a-uuid-sentinel\",\"valorCentavos\":100}"),
                400, "not-a-uuid-sentinel");

        // 400: invalid amount (zero and negative)
        assertSanitizedProblemDetail(
                postPurchase(estToken, "err-zero-amount-" + UUID.randomUUID(),
                        "{\"carteiraId\":\"" + wallet + "\",\"valorCentavos\":0}"),
                400);
        assertSanitizedProblemDetail(
                postPurchase(estToken, "err-neg-amount-" + UUID.randomUUID(),
                        "{\"carteiraId\":\"" + wallet + "\",\"valorCentavos\":-42}"),
                400);

        // 400: missing Idempotency-Key
        assertSanitizedProblemDetail(
                postPurchase(estToken, null, validBody),
                400);

        // 401: missing token and malformed token
        assertSanitizedProblemDetail(
                postPurchase(null, "err-no-token-" + UUID.randomUUID(), validBody),
                401);
        assertSanitizedProblemDetail(
                postPurchase("invalid.jwt.secret-probe-xyz", "err-bad-token-" + UUID.randomUUID(), validBody),
                401, "secret-probe-xyz");

        // 403: wrong roles (COLABORADOR and RH)
        assertSanitizedProblemDetail(
                postPurchase(token(UserProfile.COLABORADOR, COLLABORATOR),
                        "err-forbidden-colab-" + UUID.randomUUID(), validBody),
                403);
        assertSanitizedProblemDetail(
                postPurchase(token(UserProfile.RH, UUID.randomUUID()),
                        "err-forbidden-rh-" + UUID.randomUUID(), validBody),
                403);

        // 404: nonexistent wallet
        UUID missingWallet = UUID.randomUUID();
        assertSanitizedProblemDetail(
                postPurchase(estToken, "err-404-" + UUID.randomUUID(),
                        "{\"carteiraId\":\"" + missingWallet + "\",\"valorCentavos\":100}"),
                404, missingWallet.toString());

        // 409: reused Idempotency-Key with different body
        String conflictKey = "err-409-" + UUID.randomUUID();
        HttpResponse<String> initial = postPurchase(estToken, conflictKey, validBody);
        assertThat(initial.statusCode()).isEqualTo(201);
        assertSanitizedProblemDetail(
                postPurchase(estToken, conflictKey, "{\"carteiraId\":\"" + wallet + "\",\"valorCentavos\":200}"),
                409);

        // 422: insufficient balance
        assertSanitizedProblemDetail(
                postPurchase(estToken, "err-422-balance-" + UUID.randomUUID(),
                        "{\"carteiraId\":\"" + wallet + "\",\"valorCentavos\":999999}"),
                422);

        // 422: incompatible category
        UUID foodWallet = UUID.randomUUID();
        jdbc.update("INSERT INTO carteira (id, colaborador_id, categoria) VALUES (?, ?, 'ALIMENTACAO')",
                foodWallet, COLLABORATOR);
        credit(foodWallet, 1_000);
        assertSanitizedProblemDetail(
                postPurchase(estToken, "err-422-category-" + UUID.randomUUID(),
                        "{\"carteiraId\":\"" + foodWallet + "\",\"valorCentavos\":100}"),
                422);
    }

    private void assertSanitizedProblemDetail(HttpResponse<String> response, int expectedStatus,
            String... extraForbidden) {
        assertThat(response.statusCode()).isEqualTo(expectedStatus);

        String contentType = response.headers().firstValue("Content-Type").orElse("");
        String normalizedContentType = contentType.replace(" ", "").toLowerCase(Locale.ROOT);
        assertThat(normalizedContentType)
                .as("Content-Type for HTTP %d (raw=%s)", expectedStatus, contentType)
                .isEqualTo("application/problem+json;charset=utf-8");

        JsonNode body = jsonMapper.readTree(response.body());
        assertThat(body.path("status").asInt()).isEqualTo(expectedStatus);
        assertThat(body.path("title").asString("")).isNotBlank();
        String detail = body.path("detail").asString("");
        assertThat(detail).isNotBlank();

        String lowerDetail = detail.toLowerCase(Locale.ROOT);
        for (String forbidden : List.of(
                "dev.jotape12",
                "org.springframework",
                "java.util",
                "java.lang",
                "jakarta.",
                "tools.jackson",
                "com.fasterxml",
                "exception",
                "rejected value",
                "failed to convert",
                "json parse error",
                "cannot deserialize",
                "uuid has to be represented",
                SECRET.toLowerCase(Locale.ROOT),
                "jwt_secret",
                "db_password",
                "bearer ")) {
            assertThat(lowerDetail)
                    .as("detail for HTTP %d must not leak '%s': %s", expectedStatus, forbidden, detail)
                    .doesNotContain(forbidden);
        }
        for (String extra : extraForbidden) {
            assertThat(lowerDetail)
                    .as("detail for HTTP %d must not leak input '%s': %s", expectedStatus, extra, detail)
                    .doesNotContain(extra.toLowerCase(Locale.ROOT));
        }
    }

    private HttpResponse<String> postPurchase(String bearerToken, String idempotencyKey, String body) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + "/compras"))
                .timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (bearerToken != null) {
            builder.header("Authorization", "Bearer " + bearerToken);
        }
        if (idempotencyKey != null) {
            builder.header("Idempotency-Key", idempotencyKey);
        }
        return httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private void credit(UUID targetWallet, long amount) {
        jdbc.update("INSERT INTO lancamento (carteira_id, tipo, valor_centavos) VALUES (?, 'CREDITO', ?)",
                targetWallet, amount);
    }

    private long balance(UUID targetWallet) {
        return jdbc.queryForObject("SELECT COALESCE(SUM(CASE WHEN tipo IN ('CREDITO','ESTORNO') THEN valor_centavos "
                + "ELSE -valor_centavos END),0) FROM lancamento WHERE carteira_id = ?", Long.class, targetWallet);
    }

    private long debitCount(UUID targetWallet) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM lancamento WHERE carteira_id = ? AND tipo = 'DEBITO'",
                Long.class, targetWallet);
    }

    private long idempotencyRowCount(UUID establishmentId, String key) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM compra_idempotencia "
                        + "WHERE estabelecimento_id = ? AND idempotency_key = ?",
                Long.class, establishmentId, key);
    }

    private String token(UserProfile profile, UUID uid) {
        Instant now = Instant.now();
        var claims = JwtClaimsSet.builder()
                .issuer("beneficios-api")
                .subject("contract-test@example.invalid")
                .issuedAt(now)
                .expiresAt(now.plusSeconds(600))
                .claim("perfil", profile.name())
                .claim("uid", uid.toString())
                .build();
        return jwtEncoder.encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(), claims))
                .getTokenValue();
    }
}
