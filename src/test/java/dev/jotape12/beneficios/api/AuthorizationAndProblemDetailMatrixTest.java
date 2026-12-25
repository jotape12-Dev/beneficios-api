package dev.jotape12.beneficios.api;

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

/**
 * Completes the authorization and RFC 9457 ProblemDetail matrix over real HTTP (RANDOM_PORT)
 * for gaps not covered by AuthIntegrationTest, PurchaseContractTest and ReversalIntegrationTest:
 * expired/invalid JWTs across all protected endpoints, HTTP 405 (method not allowed) and HTTP 415
 * (unsupported media type), all asserting exact application/problem+json;charset=UTF-8.
 */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("local")
class AuthorizationAndProblemDetailMatrixTest {
    private static final String SECRET = "test-only-secret-with-at-least-48-bytes-long-for-hmac";
    private static final UUID RH_ID = UUID.fromString("00000000-0000-0000-0000-000000000001");
    private static final UUID COLLABORATOR_ID = UUID.fromString("00000000-0000-0000-0000-000000000002");
    private static final UUID ESTABLISHMENT_ID = UUID.fromString("00000000-0000-0000-0000-000000000003");

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry registry) {
        registry.add("DB_URL", POSTGRES::getJdbcUrl);
        registry.add("DB_USERNAME", POSTGRES::getUsername);
        registry.add("DB_PASSWORD", POSTGRES::getPassword);
        registry.add("JWT_SECRET", () -> SECRET);
        registry.add("COMPRA_OTP_KEY", () -> "test-only-otp-secret-different-and-at-least-32-bytes");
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
    void createWallet() {
        wallet = UUID.randomUUID();
        jdbc.update("INSERT INTO carteira (id, colaborador_id, categoria) VALUES (?, ?, 'REFEICAO')",
                wallet, COLLABORATOR_ID);
    }

    @Test
    void expiredAndInvalidTokensReturn401ProblemJsonUtf8AcrossAllProtectedEndpoints() throws Exception {
        String expiredColab = expiredToken(UserProfile.COLABORADOR, COLLABORATOR_ID);
        String expiredRh = expiredToken(UserProfile.RH, RH_ID);
        String expiredEstab = expiredToken(UserProfile.ESTABELECIMENTO, ESTABLISHMENT_ID);
        String malformed = "not-a-valid.jwt.token";

        String creditBody = "{\"valorCentavos\":100}";
        String purchaseBody = "{\"carteiraId\":\"" + wallet + "\",\"valorCentavos\":100}";

        for (String badToken : List.of(expiredRh, malformed)) {
            assertProblemUtf8(send("POST", "/carteiras/" + wallet + "/creditos", badToken, null,
                    "application/json", creditBody), 401);
        }
        for (String badToken : List.of(expiredColab, malformed)) {
            assertProblemUtf8(send("GET", "/carteiras/me/saldo", badToken, null, null, null), 401);
            assertProblemUtf8(send("GET", "/carteiras/me/extrato", badToken, null, null, null), 401);
        }
        for (String badToken : List.of(expiredEstab, malformed)) {
            assertProblemUtf8(send("POST", "/compras", badToken, "auth-matrix-expired",
                    "application/json", purchaseBody), 401);
            assertProblemUtf8(send("POST", "/compras/999999/estorno", badToken, null, null, null), 401);
        }
    }

    @Test
    void wrongHttpMethodsAndUnsupportedMediaTypesReturn405And415ProblemJsonUtf8() throws Exception {
        String rhToken = validToken(UserProfile.RH, RH_ID);
        String colabToken = validToken(UserProfile.COLABORADOR, COLLABORATOR_ID);
        String estabToken = validToken(UserProfile.ESTABELECIMENTO, ESTABLISHMENT_ID);

        // 405 Method Not Allowed across all 6 routes
        assertProblemUtf8(send("GET", "/auth/login", null, null, null, null), 405);
        assertProblemUtf8(send("GET", "/carteiras/" + wallet + "/creditos", rhToken, null, null, null), 405);
        assertProblemUtf8(send("POST", "/carteiras/me/saldo", colabToken, null, "application/json", "{}"), 405);
        assertProblemUtf8(send("POST", "/carteiras/me/extrato", colabToken, null, "application/json", "{}"), 405);
        assertProblemUtf8(send("GET", "/compras", estabToken, null, null, null), 405);
        assertProblemUtf8(send("GET", "/compras/1/estorno", estabToken, null, null, null), 405);

        // 415 Unsupported Media Type on JSON POST endpoints
        assertProblemUtf8(send("POST", "/carteiras/" + wallet + "/creditos", rhToken, null,
                "text/plain", "valorCentavos=100"), 415);
        assertProblemUtf8(send("POST", "/compras", estabToken, "matrix-415",
                "text/plain", "carteiraId=" + wallet), 415);
    }

    @Test
    void allSixEndpointsSucceedWithAuthorizedProfileAndRejectUnauthorizedRolesOverHttp() throws Exception {
        // 1. POST /auth/login (public)
        HttpResponse<String> loginResp = send("POST", "/auth/login", null, null, "application/json",
                "{\"username\":\"rh.demo@example.invalid\",\"password\":\"password\"}");
        assertThat(loginResp.statusCode()).isEqualTo(200);
        String rhToken = jsonMapper.readTree(loginResp.body()).path("accessToken").asString();
        String colabToken = validToken(UserProfile.COLABORADOR, COLLABORATOR_ID);
        String estabToken = validToken(UserProfile.ESTABELECIMENTO, ESTABLISHMENT_ID);

        // 2. POST /carteiras/{id}/creditos (RH=201; COLAB/ESTAB=403; anon=401)
        assertProblemUtf8(send("POST", "/carteiras/" + wallet + "/creditos", null, null,
                "application/json", "{\"valorCentavos\":1000}"), 401);
        assertProblemUtf8(send("POST", "/carteiras/" + wallet + "/creditos", colabToken, null,
                "application/json", "{\"valorCentavos\":1000}"), 403);
        assertProblemUtf8(send("POST", "/carteiras/" + wallet + "/creditos", estabToken, null,
                "application/json", "{\"valorCentavos\":1000}"), 403);
        HttpResponse<String> creditResp = send("POST", "/carteiras/" + wallet + "/creditos", rhToken, "matrix-credit",
                "application/json", "{\"valorCentavos\":1000}");
        assertThat(creditResp.statusCode()).isEqualTo(201);

        // 3. GET /carteiras/me/saldo (COLAB=200; RH/ESTAB=403; anon=401)
        assertProblemUtf8(send("GET", "/carteiras/me/saldo", null, null, null, null), 401);
        assertProblemUtf8(send("GET", "/carteiras/me/saldo", rhToken, null, null, null), 403);
        assertProblemUtf8(send("GET", "/carteiras/me/saldo", estabToken, null, null, null), 403);
        assertThat(send("GET", "/carteiras/me/saldo", colabToken, null, null, null).statusCode()).isEqualTo(200);

        // 4. GET /carteiras/me/extrato (COLAB=200; RH/ESTAB=403; anon=401)
        assertProblemUtf8(send("GET", "/carteiras/me/extrato", null, null, null, null), 401);
        assertProblemUtf8(send("GET", "/carteiras/me/extrato", rhToken, null, null, null), 403);
        assertProblemUtf8(send("GET", "/carteiras/me/extrato", estabToken, null, null, null), 403);
        assertThat(send("GET", "/carteiras/me/extrato", colabToken, null, null, null).statusCode()).isEqualTo(200);

        // 5. POST /compras (ESTAB=201; 401/403 already covered in PurchaseContractTest)
        String purchaseBody = "{\"carteiraId\":\"" + wallet + "\",\"valorCentavos\":400}";
        HttpResponse<String> purchaseResp = send("POST", "/compras", estabToken,
                "matrix-purchase-" + UUID.randomUUID(), "application/json", purchaseBody);
        assertThat(purchaseResp.statusCode()).isEqualTo(201);
        long purchaseId = jsonMapper.readTree(purchaseResp.body()).path("lancamentoId").asLong();

        // 6. POST /compras/{id}/estorno (ESTAB owner=201; RH/COLAB=403; anon=401)
        assertProblemUtf8(send("POST", "/compras/" + purchaseId + "/estorno", null, null, null, null), 401);
        assertProblemUtf8(send("POST", "/compras/" + purchaseId + "/estorno", rhToken, null, null, null), 403);
        assertProblemUtf8(send("POST", "/compras/" + purchaseId + "/estorno", colabToken, null, null, null), 403);
        assertThat(send("POST", "/compras/" + purchaseId + "/estorno", estabToken, null, null, null).statusCode())
                .isEqualTo(201);
    }

    private void assertProblemUtf8(HttpResponse<String> response, int expectedStatus) {
        assertThat(response.statusCode()).isEqualTo(expectedStatus);
        String contentType = response.headers().firstValue("Content-Type").orElse("");
        assertThat(contentType.replace(" ", "").toLowerCase(Locale.ROOT))
                .as("Content-Type for HTTP %d (raw=%s)", expectedStatus, contentType)
                .isEqualTo("application/problem+json;charset=utf-8");
        JsonNode body = jsonMapper.readTree(response.body());
        assertThat(body.path("status").asInt()).isEqualTo(expectedStatus);
        assertThat(body.path("title").asString("")).isNotBlank();
        assertThat(body.path("detail").asString("")).isNotBlank();
    }

    private HttpResponse<String> send(String method, String path, String bearerToken,
            String idempotencyKey, String contentType, String body) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + path))
                .timeout(Duration.ofSeconds(10));
        if (bearerToken != null) {
            builder.header("Authorization", "Bearer " + bearerToken);
        }
        if (idempotencyKey != null) {
            builder.header("Idempotency-Key", idempotencyKey);
        }
        if (contentType != null) {
            builder.header("Content-Type", contentType);
        }
        if ("GET".equals(method)) {
            builder.GET();
        } else {
            builder.method(method, body == null
                    ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofString(body));
        }
        return httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private String validToken(UserProfile profile, UUID uid) {
        Instant now = Instant.now();
        return encode(profile, uid, now, now.plusSeconds(600));
    }

    private String expiredToken(UserProfile profile, UUID uid) {
        Instant now = Instant.now();
        return encode(profile, uid, now.minusSeconds(120), now.minusSeconds(60));
    }

    private String encode(UserProfile profile, UUID uid, Instant issuedAt, Instant expiresAt) {
        var claims = JwtClaimsSet.builder()
                .issuer("beneficios-api")
                .subject("matrix-test@example.invalid")
                .issuedAt(issuedAt)
                .expiresAt(expiresAt)
                .claim("perfil", profile.name())
                .claim("uid", uid.toString())
                .build();
        return jwtEncoder.encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(), claims))
                .getTokenValue();
    }
}
