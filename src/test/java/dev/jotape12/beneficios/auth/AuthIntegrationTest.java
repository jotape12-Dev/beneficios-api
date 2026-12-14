package dev.jotape12.beneficios.auth;

import dev.jotape12.beneficios.user.UserProfile;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import com.nimbusds.jose.jwk.source.ImmutableSecret;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@Testcontainers
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("local")
class AuthIntegrationTest {
    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry registry) {
        registry.add("DB_URL", POSTGRES::getJdbcUrl);
        registry.add("DB_USERNAME", POSTGRES::getUsername);
        registry.add("DB_PASSWORD", POSTGRES::getPassword);
        registry.add("JWT_SECRET", () -> "test-only-secret-with-at-least-32-bytes");
    }

    @Autowired MockMvc http;
    @Autowired JwtDecoder jwtDecoder;
    @Autowired JwtEncoder jwtEncoder;

    @Test
    void loginReturnsSignedJwtWithExpectedClaims() throws Exception {
        var result = http.perform(post("/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"colaborador.demo@example.invalid\",\"password\":\"password\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.tokenType").value("Bearer"))
                .andExpect(jsonPath("$.expiresAt").isNotEmpty()).andReturn();
        Matcher tokenMatch = Pattern.compile("\\\"accessToken\\\":\\\"([^\\\"]+)\\\"")
                .matcher(result.getResponse().getContentAsString());
        assertThat(tokenMatch.find()).isTrue();
        Jwt jwt = jwtDecoder.decode(tokenMatch.group(1));
        assertThat(jwt.getSubject()).isEqualTo("colaborador.demo@example.invalid");
        assertThat(jwt.getClaimAsString("perfil")).isEqualTo(UserProfile.COLABORADOR.name());
        assertThat(jwt.getClaimAsString("uid")).isEqualTo("00000000-0000-0000-0000-000000000002");
        assertThat(jwt.getExpiresAt()).isAfter(java.time.Instant.now().plusSeconds(3500));
    }

    @Test
    void wrongPasswordReturnsUnauthorizedProblemDetail() throws Exception {
        http.perform(post("/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"colaborador.demo@example.invalid\",\"password\":\"wrong\"}"))
                .andExpect(status().isUnauthorized()).andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.status").value(401));
    }

    @Test
    void invalidBodyReturnsBadRequestProblemDetail() throws Exception {
        http.perform(post("/auth/login").contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isBadRequest()).andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.status").value(400));
    }

    @Test
    void unauthenticatedProtectedPathReturnsProblemDetail() throws Exception {
        http.perform(post("/auth/restricted"))
                .andExpect(status().isUnauthorized()).andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.status").value(401));
    }

    @Test
    void expiredInvalidSignatureWrongAlgorithmAndMissingIssuedAtAreUnauthorized() throws Exception {
        Instant now = Instant.now();
        assertRejected(encode(jwtEncoder, MacAlgorithm.HS256, now.minusSeconds(7200), now.minusSeconds(3600), true));

        JwtEncoder wrongKeyEncoder = new NimbusJwtEncoder(new ImmutableSecret<>(
                new SecretKeySpec("another-test-key-that-is-at-least-thirty-two-bytes".getBytes(StandardCharsets.UTF_8), "HmacSHA256")));
        assertRejected(encode(wrongKeyEncoder, MacAlgorithm.HS256, now, now.plusSeconds(3600), true));

        JwtEncoder hs384Encoder = new NimbusJwtEncoder(new ImmutableSecret<>(
                new SecretKeySpec("different-test-key-with-at-least-sixty-four-bytes-for-hs384-verification".getBytes(StandardCharsets.UTF_8), "HmacSHA384")));
        assertRejected(encode(hs384Encoder, MacAlgorithm.HS384, now, now.plusSeconds(3600), true));
        assertRejected(unsignedToken(now));
        assertRejected(encode(jwtEncoder, MacAlgorithm.HS256, now, now.plusSeconds(3600), false));
    }

    private void assertRejected(String token) throws Exception {
        http.perform(post("/auth/restricted").header("Authorization", "Bearer " + token))
                .andExpect(status().isUnauthorized()).andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.status").value(401));
    }

    private String encode(JwtEncoder encoder, MacAlgorithm algorithm, Instant issuedAt, Instant expiresAt,
            boolean includeIssuedAt) {
        JwtClaimsSet.Builder claims = JwtClaimsSet.builder().issuer("beneficios-api")
                .subject("token.test@example.invalid").expiresAt(expiresAt)
                .claim("perfil", "COLABORADOR").claim("uid", "00000000-0000-0000-0000-000000000002");
        if (includeIssuedAt) claims.issuedAt(issuedAt);
        return encoder.encode(JwtEncoderParameters.from(JwsHeader.with(algorithm).build(), claims.build())).getTokenValue();
    }

    private String unsignedToken(Instant now) {
        String header = Base64.getUrlEncoder().withoutPadding().encodeToString("{\"alg\":\"none\"}".getBytes(StandardCharsets.UTF_8));
        String claims = "{\"iss\":\"beneficios-api\",\"sub\":\"token.test@example.invalid\",\"iat\":"
                + now.getEpochSecond() + ",\"exp\":" + now.plusSeconds(3600).getEpochSecond() + "}";
        return header + "." + Base64.getUrlEncoder().withoutPadding().encodeToString(claims.getBytes(StandardCharsets.UTF_8)) + ".";
    }
}
