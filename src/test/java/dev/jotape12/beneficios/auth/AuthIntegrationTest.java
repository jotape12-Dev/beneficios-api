package dev.jotape12.beneficios.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.nimbusds.jose.JWEAlgorithm;
import com.nimbusds.jose.JWEHeader;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.JWSObject;
import com.nimbusds.jose.Payload;
import com.nimbusds.jose.crypto.DirectEncrypter;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jose.jwk.source.ImmutableSecret;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.EncryptedJWT;
import dev.jotape12.beneficios.user.UserProfile;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.crypto.spec.SecretKeySpec;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@ActiveProfiles("local")
@Import(TestAuthorizationConfiguration.class)
class AuthIntegrationTest {
    private static final String TEST_JWT_SECRET = "test-only-secret-with-at-least-48-bytes-long-for-hmac";
    private static final String COLLABORATOR = "colaborador.demo@example.invalid";
    private static final String VALID_BODY = "{\"username\":\"" + COLLABORATOR + "\",\"password\":\"password\"}";

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry registry) {
        registry.add("DB_URL", POSTGRES::getJdbcUrl);
        registry.add("DB_USERNAME", POSTGRES::getUsername);
        registry.add("DB_PASSWORD", POSTGRES::getPassword);
        registry.add("JWT_SECRET", () -> TEST_JWT_SECRET);
    }

    @Autowired MockMvc http;
    @Autowired JwtDecoder jwtDecoder;
    @Autowired JwtEncoder jwtEncoder;
    @Autowired JdbcTemplate jdbc;
    @LocalServerPort int port;

    @Test
    void loginReturnsSignedJwtWithExpectedClaims() throws Exception {
        MvcResult result = http.perform(post("/auth/login").contentType(MediaType.APPLICATION_JSON).content(VALID_BODY))
                .andExpect(status().isOk()).andExpect(jsonPath("$.tokenType").value("Bearer"))
                .andExpect(jsonPath("$.expiresAt").isNotEmpty()).andReturn();
        Matcher tokenMatch = Pattern.compile("\\\"accessToken\\\":\\\"([^\\\"]+)\\\"")
                .matcher(result.getResponse().getContentAsString());
        assertThat(tokenMatch.find()).isTrue();
        Jwt jwt = jwtDecoder.decode(tokenMatch.group(1));
        assertThat(jwt.getSubject()).isEqualTo(COLLABORATOR);
        assertThat(jwt.getClaimAsString("perfil")).isEqualTo(UserProfile.COLABORADOR.name());
        assertThat(jwt.getClaimAsString("uid")).isEqualTo("00000000-0000-0000-0000-000000000002");
        assertThat(jwt.getExpiresAt()).isAfter(Instant.now().plusSeconds(3500));
    }

    @Test
    void wrongPasswordAndUnknownUsernameReturnIdenticalProblemDetails() throws Exception {
        MvcResult wrongPassword = http.perform(post("/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + COLLABORATOR + "\",\"password\":\"wrong-pass\"}"))
                .andExpect(status().isUnauthorized()).andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.status").value(401)).andReturn();
        MvcResult unknownUser = http.perform(post("/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"missing@example.invalid\",\"password\":\"wrong-pass\"}"))
                .andExpect(status().isUnauthorized()).andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.status").value(401)).andReturn();

        assertThat(unknownUser.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .isEqualTo(wrongPassword.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    @Test
    void invalidJsonReturnsBadRequestProblemDetail() throws Exception {
        http.perform(post("/auth/login").contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentType(new MediaType(MediaType.APPLICATION_PROBLEM_JSON,
                        StandardCharsets.UTF_8)))
                .andExpect(jsonPath("$.status").value(400));
    }

    @Test
    void shortPasswordReturnsUnauthorizedWithoutExposingItsValue() throws Exception {
        String rejectedPassword = "segredo";
        MvcResult result = http.perform(post("/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + COLLABORATOR + "\",\"password\":\""
                                + rejectedPassword + "\"}"))
                .andExpect(status().isUnauthorized())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.status").value(401)).andReturn();

        String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(body).doesNotContain("AuthController", "rejected value", rejectedPassword);
    }

    @Test
    void missingPasswordValidationDoesNotExposeControllerSignatureOrRejectedValue() throws Exception {
        MvcResult result = http.perform(post("/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + COLLABORATOR + "\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentType(new MediaType(MediaType.APPLICATION_PROBLEM_JSON,
                        StandardCharsets.UTF_8)))
                .andExpect(jsonPath("$.detail").exists()).andReturn();

        String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(body).contains("password");
        assertThat(body).doesNotContain("AuthController", "rejected value");
        assertThat(body).contains("não pode ficar em branco");
    }

    @Test
    void blankPasswordValidationDoesNotExposeControllerSignatureOrRejectedValue() throws Exception {
        MvcResult result = http.perform(post("/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + COLLABORATOR + "\",\"password\":\"\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentType(new MediaType(MediaType.APPLICATION_PROBLEM_JSON,
                        StandardCharsets.UTF_8)))
                .andExpect(jsonPath("$.detail").exists()).andReturn();

        String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(body).contains("password", "não pode ficar em branco");
        assertThat(body).doesNotContain("AuthController", "rejected value");
    }

    @Test
    void unsupportedContentTypeReturns415ProblemDetailWithoutSessionCookie() throws Exception {
        http.perform(post("/auth/login").contentType(MediaType.TEXT_PLAIN).content("hello"))
                .andExpect(status().isUnsupportedMediaType())
                .andExpect(content().contentType(new MediaType(MediaType.APPLICATION_PROBLEM_JSON,
                        StandardCharsets.UTF_8)))
                .andExpect(jsonPath("$.status").value(415))
                .andExpect(jsonPath("$.detail").value("A requisição não pôde ser processada."))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.header()
                        .doesNotExist("Set-Cookie"));
    }

    @Test
    void anonymousRequestsAreStatelessAndProblemDetailUsesUtf8() throws Exception {
        HttpResponse<String> response = HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/auth/restricted")).GET().build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertThat(response.statusCode()).isEqualTo(401);
        assertThat(response.headers().firstValue("Content-Type").orElse("")).containsIgnoringCase("charset=UTF-8");
        assertThat(response.headers().firstValue("Set-Cookie")).isEmpty();
        assertThat(response.body()).contains("Autenticação necessária");
    }

    @Test
    void profileMapsToRoleAndAccessDeniedProblemDetailUsesUtf8() throws Exception {
        String collaboratorToken = token("COLABORADOR", Instant.now(), Instant.now().plusSeconds(3600));
        http.perform(get("/test-authorized/colaborador").header("Authorization", "Bearer " + collaboratorToken))
                .andExpect(status().isOk());

        MvcResult denied = http.perform(get("/test-authorized/rh").header("Authorization", "Bearer " + collaboratorToken))
                .andExpect(status().isForbidden())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.header()
                        .doesNotExist("Set-Cookie"))
                .andExpect(jsonPath("$.status").value(403)).andReturn();
        assertThat(denied.getResponse().getCharacterEncoding()).isEqualToIgnoringCase("UTF-8");
        assertThat(denied.getResponse().getContentType()).containsIgnoringCase("charset=UTF-8");
        assertThat(denied.getResponse().getContentAsString(StandardCharsets.UTF_8)).contains("Acesso negado");
    }

    @Test
    void mvcNotFoundForAuthenticatedRequestReturnsProblemDetail() throws Exception {
        String collaboratorToken = token("COLABORADOR", Instant.now(), Instant.now().plusSeconds(3600));
        http.perform(get("/route-that-does-not-exist")
                        .header("Authorization", "Bearer " + collaboratorToken))
                .andExpect(status().isNotFound())
                .andExpect(content().contentType(new MediaType(MediaType.APPLICATION_PROBLEM_JSON,
                        StandardCharsets.UTF_8)))
                .andExpect(jsonPath("$.status").value(404));
    }

    @Test
    void malformedJwtReturns401ProblemDetail() throws Exception {
        assertRejected("not.a.jwt");
    }

    @Test
    void jweReturns401ProblemDetailInsteadOfServerError() throws Exception {
        assertRejected(encryptedToken(Instant.now()));
    }

    @Test
    void expiredTokenWithZeroClockSkewReturns401() throws Exception {
        Instant now = Instant.now();
        assertRejected(encode(jwtEncoder, MacAlgorithm.HS256, "COLABORADOR", now.minusSeconds(10), now.minusSeconds(2), true, true));
    }

    @Test
    void wrongSignatureReturns401() throws Exception {
        Instant now = Instant.now();
        JwtEncoder wrongKeyEncoder = new NimbusJwtEncoder(new ImmutableSecret<>(
                new SecretKeySpec("another-test-key-that-is-at-least-thirty-two-bytes".getBytes(StandardCharsets.UTF_8), "HmacSHA256")));
        assertRejected(encode(wrongKeyEncoder, MacAlgorithm.HS256, "COLABORADOR", now, now.plusSeconds(3600), true, true));
    }

    @Test
    void hs384WithCorrectSecretAndUnsignedTokenReturn401() throws Exception {
        Instant now = Instant.now();
        assertRejected(signedToken(JWSAlgorithm.HS384, "COLABORADOR", now, now.plusSeconds(3600)));
        assertRejected(unsignedToken(now));
    }

    @Test
    void missingExpAndMissingIatReturn401() throws Exception {
        Instant now = Instant.now();
        assertRejected(encode(jwtEncoder, MacAlgorithm.HS256, "COLABORADOR", now, null, true, false));
        assertRejected(encode(jwtEncoder, MacAlgorithm.HS256, "COLABORADOR", now, now.plusSeconds(3600), false, true));
    }

    @Test
    void nullIatReturns401InsteadOfBeingSynthesizedFromExp() throws Exception {
        assertRejected(signedNullIatToken(Instant.now()));
    }

    @Test
    void blankOrUnknownProfileReturns401() throws Exception {
        Instant now = Instant.now();
        assertRejected(encode(jwtEncoder, MacAlgorithm.HS256, " ", now, now.plusSeconds(3600), true, true));
        assertRejected(encode(jwtEncoder, MacAlgorithm.HS256, "UNKNOWN", now, now.plusSeconds(3600), true, true));
        assertRejected(encode(jwtEncoder, MacAlgorithm.HS256, "COLABORADOR", now, null, true, false));
        assertRejected(signedNullIatToken(now));
        assertRejected(encode(jwtEncoder, MacAlgorithm.HS256, " ", now, now.plusSeconds(3600), true, true));
        assertRejected(encode(jwtEncoder, MacAlgorithm.HS256, "UNKNOWN", now, now.plusSeconds(3600), true, true));
    }

    @Test
    void localSeedIsRepeatableAndDoesNotOccupyVersionTwo() {
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM app_user", Integer.class)).isEqualTo(3);
        assertThat(jdbc.queryForObject("SELECT version FROM flyway_schema_history WHERE description = 'seed local users'",
                String.class)).isNull();
    }

    private void assertRejected(String token) throws Exception {
        http.perform(get("/test-authorized/colaborador").header("Authorization", "Bearer " + token))
                .andExpect(status().isUnauthorized())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.status").value(401));
    }

    private String token(String profile, Instant issuedAt, Instant expiresAt) {
        return encode(jwtEncoder, MacAlgorithm.HS256, profile, issuedAt, expiresAt, true, true);
    }

    private String encode(JwtEncoder encoder, MacAlgorithm algorithm, String profile, Instant issuedAt,
            Instant expiresAt, boolean includeIssuedAt, boolean includeExpiration) {
        JwtClaimsSet.Builder claims = JwtClaimsSet.builder().issuer("beneficios-api")
                .subject("token.test@example.invalid")
                .claim("perfil", profile).claim("uid", "00000000-0000-0000-0000-000000000002");
        if (includeIssuedAt) claims.issuedAt(issuedAt);
        if (includeExpiration) claims.expiresAt(expiresAt);
        return encoder.encode(JwtEncoderParameters.from(JwsHeader.with(algorithm).build(), claims.build())).getTokenValue();
    }

    private String signedNullIatToken(Instant now) throws Exception {
        String claims = "{\"iss\":\"beneficios-api\",\"sub\":\"token.test@example.invalid\",\"iat\":null,\"exp\":"
                + now.plusSeconds(3600).getEpochSecond() + ",\"perfil\":\"COLABORADOR\",\"uid\":\"00000000-0000-0000-0000-000000000002\"}";
        JWSObject token = new JWSObject(new JWSHeader(JWSAlgorithm.HS256), new Payload(claims));
        token.sign(new MACSigner(TEST_JWT_SECRET.getBytes(StandardCharsets.UTF_8)));
        return token.serialize();
    }

    private String signedToken(JWSAlgorithm algorithm, String profile, Instant issuedAt, Instant expiresAt)
            throws Exception {
        String claims = "{\"iss\":\"beneficios-api\",\"sub\":\"token.test@example.invalid\",\"iat\":"
                + issuedAt.getEpochSecond() + ",\"exp\":" + expiresAt.getEpochSecond()
                + ",\"perfil\":\"" + profile + "\",\"uid\":\"00000000-0000-0000-0000-000000000002\"}";
        JWSObject token = new JWSObject(new JWSHeader(algorithm), new Payload(claims));
        token.sign(new MACSigner(TEST_JWT_SECRET.getBytes(StandardCharsets.UTF_8)));
        return token.serialize();
    }

    private String encryptedToken(Instant now) throws Exception {
        JWTClaimsSet claims = new JWTClaimsSet.Builder().issuer("beneficios-api")
                .subject("token.test@example.invalid").issueTime(Date.from(now))
                .expirationTime(Date.from(now.plusSeconds(3600))).build();
        EncryptedJWT token = new EncryptedJWT(new JWEHeader(JWEAlgorithm.DIR,
                com.nimbusds.jose.EncryptionMethod.A128GCM), claims);
        token.encrypt(new DirectEncrypter("sixteen-byte-key".getBytes(StandardCharsets.UTF_8)));
        return token.serialize();
    }

    private String unsignedToken(Instant now) {
        String header = Base64.getUrlEncoder().withoutPadding()
                .encodeToString("{\"alg\":\"none\"}".getBytes(StandardCharsets.UTF_8));
        String claims = "{\"iss\":\"beneficios-api\",\"sub\":\"token.test@example.invalid\",\"iat\":"
                + now.getEpochSecond() + ",\"exp\":" + now.plusSeconds(3600).getEpochSecond() + "}";
        return header + "." + Base64.getUrlEncoder().withoutPadding()
                .encodeToString(claims.getBytes(StandardCharsets.UTF_8)) + ".";
    }
}
