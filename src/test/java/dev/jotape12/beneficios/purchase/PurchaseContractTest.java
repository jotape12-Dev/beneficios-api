package dev.jotape12.beneficios.purchase;

import static org.assertj.core.api.Assertions.assertThat;

import dev.jotape12.beneficios.user.UserProfile;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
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
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Contract tests over real HTTP (Tomcat RANDOM_PORT) covering wire-level ProblemDetail
 * headers (application/problem+json;charset=UTF-8) and $.detail sanitization across
 * 400/401/403/404/409/422/503 without duplicating PurchaseIntegrationTest scenarios.
 */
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
        registry.add("COMPRA_OTP_KEY", () -> "test-only-otp-secret-different-and-at-least-32-bytes");
        registry.add("app.wallet.lock-timeout", () -> "500ms");
    }

    @LocalServerPort
    int port;

    @Autowired
    JwtEncoder jwtEncoder;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    JsonMapper jsonMapper;

    @Autowired
    PlatformTransactionManager transactionManager;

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
    void purchaseErrorMatrixReturnsProblemJsonUtf8WithSanitizedDetail() throws Exception {
        credit(wallet, 500);
        String estToken = token(UserProfile.ESTABELECIMENTO, ESTABLISHMENT);
        String validBody = "{\"carteiraId\":\"" + wallet + "\",\"valorCentavos\":100}";

        // 400: broken JSON, non-UUID carteiraId, invalid amounts, missing Idempotency-Key
        assertSanitizedProblemDetail(
                postPurchase(estToken, "err-broken-json-" + UUID.randomUUID(), "{broken-json-payload"),
                400, "broken-json-payload");
        assertSanitizedProblemDetail(
                postPurchase(estToken, "err-bad-uuid-" + UUID.randomUUID(),
                        "{\"carteiraId\":\"not-a-uuid-sentinel\",\"valorCentavos\":100}"),
                400, "not-a-uuid-sentinel");
        assertSanitizedProblemDetail(
                postPurchase(estToken, "err-zero-amount-" + UUID.randomUUID(),
                        "{\"carteiraId\":\"" + wallet + "\",\"valorCentavos\":0}"),
                400);
        assertSanitizedProblemDetail(
                postPurchase(estToken, "err-neg-amount-" + UUID.randomUUID(),
                        "{\"carteiraId\":\"" + wallet + "\",\"valorCentavos\":-42}"),
                400);
        assertSanitizedProblemDetail(postPurchase(estToken, null, validBody), 400);

        // 401: missing token and malformed Bearer token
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

        // 422: insufficient balance and incompatible category
        assertSanitizedProblemDetail(
                postPurchase(estToken, "err-422-balance-" + UUID.randomUUID(),
                        "{\"carteiraId\":\"" + wallet + "\",\"valorCentavos\":999999}"),
                422);
        UUID foodWallet = UUID.randomUUID();
        jdbc.update("INSERT INTO carteira (id, colaborador_id, categoria) VALUES (?, ?, 'ALIMENTACAO')",
                foodWallet, COLLABORATOR);
        credit(foodWallet, 1_000);
        assertSanitizedProblemDetail(
                postPurchase(estToken, "err-422-category-" + UUID.randomUUID(),
                        "{\"carteiraId\":\"" + foodWallet + "\",\"valorCentavos\":100}"),
                422);

        // 503: lock timeout while wallet is held FOR SHARE
        assertLockTimeoutProblemDetail(estToken, validBody);
    }

    private void assertLockTimeoutProblemDetail(String estToken, String validBody) throws Exception {
        CountDownLatch acquired = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        Future<?> holder = executor.submit(() -> new TransactionTemplate(transactionManager).executeWithoutResult(s -> {
            jdbc.query("SELECT id FROM carteira WHERE id = ? FOR SHARE", rs -> {
                rs.next();
                acquired.countDown();
            }, wallet);
            try {
                if (!release.await(5, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("release timeout");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }));
        try {
            assertThat(acquired.await(5, TimeUnit.SECONDS)).isTrue();
            assertSanitizedProblemDetail(
                    postPurchase(estToken, "err-503-" + UUID.randomUUID(), validBody),
                    503, "55P03", "lock_timeout");
        } finally {
            release.countDown();
            holder.get(5, TimeUnit.SECONDS);
            executor.shutdownNow();
        }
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
                    .as("detail for HTTP %d must not leak '%s': %s", expectedStatus, extra, detail)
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
