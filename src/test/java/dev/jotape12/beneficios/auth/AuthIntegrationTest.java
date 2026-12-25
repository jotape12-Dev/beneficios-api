package dev.jotape12.beneficios.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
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
import com.nimbusds.jwt.EncryptedJWT;
import com.nimbusds.jwt.JWTClaimsSet;
import dev.jotape12.beneficios.user.UserProfile;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessException;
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
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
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
    private static final UUID RH_ID = UUID.fromString("00000000-0000-0000-0000-000000000001");
    private static final UUID ESTABLISHMENT_ID = UUID.fromString("00000000-0000-0000-0000-000000000003");

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry registry) {
        registry.add("DB_URL", POSTGRES::getJdbcUrl);
        registry.add("DB_USERNAME", POSTGRES::getUsername);
        registry.add("DB_PASSWORD", POSTGRES::getPassword);
        registry.add("JWT_SECRET", () -> TEST_JWT_SECRET);
        registry.add("COMPRA_OTP_KEY", () -> "test-only-otp-secret-different-and-at-least-32-bytes");
        registry.add("app.wallet.lock-timeout", () -> "2s");
    }

    @Autowired MockMvc http;
    @Autowired JwtDecoder jwtDecoder;
    @Autowired JwtEncoder jwtEncoder;
    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager transactionManager;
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
        assertThat(jwt.getExpiresAt()).isAfter(Instant.now().plusSeconds(800)).isBefore(Instant.now().plusSeconds(1000));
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
    void invalidLoginFieldsUsePortugueseValidationMessages() throws Exception {
        MvcResult response = http.perform(post("/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\" \",\"password\":\" \"}"))
                .andExpect(status().isBadRequest()).andReturn();

        String body = response.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(body).contains("username: não pode ficar em branco", "password: não pode ficar em branco")
                .doesNotContain("must not be blank");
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
    void tokenWithoutUidReturns401InsteadOfFailingInBusinessEndpoint() throws Exception {
        assertRejected(signedTokenWithoutUid(Instant.now()));
    }

    @Test
    void tokenWithMalformedUidReturns401() throws Exception {
        assertRejected(signedTokenWithUid("not-a-uuid", Instant.now()));
    }

    @Test
    void validRhCreditIsAppendOnlyAndUpdatesBalanceByExactLongAmount() throws Exception {
        UUID collaboratorId = createCollaborator();
        UUID mealWallet = createWallet(collaboratorId, "REFEICAO");
        UUID foodWallet = createWallet(collaboratorId, "ALIMENTACAO");
        String rh = tokenFor("RH", RH_ID);

        credit(rh, mealWallet, "50000").andExpect(status().isCreated())
                .andExpect(jsonPath("$.valorCentavos").value(50000));
        credit(rh, mealWallet, "1").andExpect(status().isCreated());
        credit(rh, foodWallet, "1").andExpect(status().isCreated());

        http.perform(get("/carteiras/me/saldo").header("Authorization", "Bearer " + tokenFor("COLABORADOR", collaboratorId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].carteiraId").exists())
                .andExpect(jsonPath("$[0].saldoCentavos").exists());
        assertThat(balance(mealWallet)).isEqualTo(50001L);
        assertThat(balance(foodWallet)).isEqualTo(1L);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lancamento WHERE carteira_id = ? AND tipo = 'CREDITO'",
                Integer.class, mealWallet)).isEqualTo(2);
    }

    @Test
    void creditRejectsInvalidNumericRepresentationsWithoutChangingLedger() throws Exception {
        UUID wallet = createWallet(createCollaborator(), "REFEICAO");
        String rh = tokenFor("RH", RH_ID);
        Map<String, String> invalidBodies = Map.of(
                "{\"valorCentavos\":0}", "Corpo da requisição inválido: valorCentavos: deve ser maior que zero",
                "{\"valorCentavos\":-1}", "Corpo da requisição inválido: valorCentavos: deve ser maior que zero",
                "{\"valorCentavos\":-50000}", "Corpo da requisição inválido: valorCentavos: deve ser maior que zero",
                "{\"valorCentavos\":null}", "Corpo da requisição inválido: valorCentavos: não pode ser nulo",
                "{\"valorCentavos\":10.50}", "A requisição não pôde ser processada.",
                "{\"valorCentavos\":10.0}", "A requisição não pôde ser processada.",
                "{\"valorCentavos\":\"500\"}", "A requisição não pôde ser processada.",
                "{\"valorCentavos\":true}", "A requisição não pôde ser processada.",
                "{\"valorCentavos\":9223372036854775808}", "A requisição não pôde ser processada.",
                "{invalid", "A requisição não pôde ser processada.");

        for (Map.Entry<String, String> invalidBody : invalidBodies.entrySet()) {
            MvcResult result = http.perform(post("/carteiras/{id}/creditos", wallet)
                            .header("Authorization", "Bearer " + rh)
                            .header("Idempotency-Key", UUID.randomUUID().toString())
                            .contentType(MediaType.APPLICATION_JSON).content(invalidBody.getKey()))
                    .andExpect(status().isBadRequest())
                    .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                    .andExpect(jsonPath("$.detail").value(invalidBody.getValue())).andReturn();
            assertThat(result.getResponse().getContentAsString(StandardCharsets.UTF_8))
                    .doesNotContain("HttpMessageNotReadableException", "JsonMappingException", "tools.jackson",
                            "com.fasterxml.jackson", "NumberFormatException");
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lancamento WHERE carteira_id = ?", Integer.class, wallet))
                .isZero();
    }

    @Test
    void creditReturnsNotFoundForMissingWalletAndBadRequestForMalformedId() throws Exception {
        String rh = tokenFor("RH", RH_ID);
        http.perform(post("/carteiras/{id}/creditos", UUID.randomUUID()).header("Authorization", "Bearer " + rh)
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"valorCentavos\":1}"))
                .andExpect(status().isNotFound())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON));
        http.perform(post("/carteiras/not-a-uuid/creditos").header("Authorization", "Bearer " + rh)
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"valorCentavos\":1}"))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON));
    }

    @Test
    void onlyRhCanCreditAndWrongProfilesCannotProbeWalletExistence() throws Exception {
        UUID collaboratorId = createCollaborator();
        UUID wallet = createWallet(collaboratorId, "REFEICAO");
        for (String token : List.of(tokenFor("COLABORADOR", collaboratorId),
                tokenFor("ESTABELECIMENTO", ESTABLISHMENT_ID))) {
            http.perform(post("/carteiras/{id}/creditos", wallet).header("Authorization", "Bearer " + token)
                            .contentType(MediaType.APPLICATION_JSON).content("{\"valorCentavos\":1}"))
                    .andExpect(status().isForbidden())
                    .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON));
            http.perform(post("/carteiras/{id}/creditos", UUID.randomUUID()).header("Authorization", "Bearer " + token)
                            .contentType(MediaType.APPLICATION_JSON).content("{\"valorCentavos\":1}"))
                    .andExpect(status().isForbidden());
        }
        http.perform(post("/carteiras/{id}/creditos", wallet)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"valorCentavos\":1}"))
                .andExpect(status().isUnauthorized())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.status").value(401));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lancamento WHERE carteira_id = ?", Integer.class, wallet))
                .isZero();
    }

    @Test
    void creditRequiresValidAuthenticationBeforeWalletOrBodyValidation() throws Exception {
        for (String walletId : List.of(UUID.randomUUID().toString(), "not-a-uuid")) {
            http.perform(post("/carteiras/{id}/creditos", walletId)
                            .contentType(MediaType.APPLICATION_JSON).content("{\"valorCentavos\":0}"))
                    .andExpect(status().isUnauthorized())
                    .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON));
        }
        http.perform(post("/carteiras/{id}/creditos", UUID.randomUUID())
                        .header("Authorization", "Bearer not.a.jwt")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"valorCentavos\":1}"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void balanceUsesUidOwnsOnlyAndSafelyConvertsPostgresNumericSumToLong() throws Exception {
        UUID collaboratorId = createCollaborator();
        UUID otherCollaboratorId = createCollaborator();
        UUID ownWallet = createWallet(collaboratorId, "REFEICAO");
        UUID ownEmptyWallet = createWallet(collaboratorId, "ALIMENTACAO");
        UUID otherWallet = createWallet(otherCollaboratorId, "REFEICAO");
        String rh = tokenFor("RH", RH_ID);
        // Soma acima de 32 bits: direto no banco, porque o teto por crédito não deixa chegar aqui pela API.
        insertLedger(ownWallet, "CREDITO", 2_000_000_000L, null, Instant.parse("2025-12-31T00:00:00Z"));
        insertLedger(ownWallet, "CREDITO", 2_000_000_000L, null, Instant.parse("2025-12-31T00:00:01Z"));
        insertLedger(ownWallet, "DEBITO", 100L, null, Instant.parse("2026-01-01T00:00:00Z"));
        insertLedger(ownWallet, "ESTORNO", 50L, null, Instant.parse("2026-01-01T00:00:01Z"));
        credit(rh, otherWallet, "700").andExpect(status().isCreated());

        MvcResult response = http.perform(get("/carteiras/me/saldo")
                        .header("Authorization", "Bearer " + tokenFor("COLABORADOR", collaboratorId)))
                .andExpect(status().isOk()).andReturn();
        List<?> returnedBalances = com.jayway.jsonpath.JsonPath.read(
                response.getResponse().getContentAsString(), "$[*].saldoCentavos");
        List<Long> balancesAsLongs = returnedBalances.stream()
                .map(Number.class::cast).map(Number::longValue).toList();
        assertThat(balancesAsLongs).containsExactlyInAnyOrder(3_999_999_950L, 0L);
        assertThat(balance(ownWallet)).isEqualTo(3_999_999_950L);
        assertThat(balance(ownEmptyWallet)).isZero();

        http.perform(get("/carteiras/me/saldo")
                        .header("Authorization", "Bearer " + tokenFor("COLABORADOR", otherCollaboratorId)))
                .andExpect(status().isOk()).andExpect(jsonPath("$[0].saldoCentavos").value(700));
    }

    @Test
    void balanceAndStatementRequireCollaboratorRoleAndStatementIsPagedStableAndIsolated() throws Exception {
        UUID collaboratorId = createCollaborator();
        UUID otherCollaboratorId = createCollaborator();
        UUID ownWallet = createWallet(collaboratorId, "REFEICAO");
        UUID otherWallet = createWallet(otherCollaboratorId, "REFEICAO");
        Instant sameTimestamp = Instant.parse("2026-02-03T04:05:06Z");
        List<Long> insertedIds = new ArrayList<>();
        for (int i = 0; i < 25; i++) {
            insertedIds.add(insertLedger(ownWallet, "CREDITO", i + 1L, null, sameTimestamp));
        }
        insertLedger(otherWallet, "CREDITO", 99L, null, sameTimestamp.plusSeconds(1));
        String collaborator = "Bearer " + tokenFor("COLABORADOR", collaboratorId);

        MvcResult defaultPage = http.perform(get("/carteiras/me/extrato").header("Authorization", collaborator))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(25))
                .andExpect(jsonPath("$.totalPages").value(2))
                .andExpect(jsonPath("$.content.length()").value(20)).andReturn();
        MvcResult page0 = http.perform(get("/carteiras/me/extrato?page=0&size=10").header("Authorization", collaborator))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(25))
                .andExpect(jsonPath("$.totalPages").value(3)).andExpect(jsonPath("$.content.length()").value(10)).andReturn();
        MvcResult page1 = http.perform(get("/carteiras/me/extrato?page=1&size=10").header("Authorization", collaborator))
                .andExpect(status().isOk()).andExpect(jsonPath("$.content.length()").value(10)).andReturn();
        MvcResult page2 = http.perform(get("/carteiras/me/extrato?page=2&size=10").header("Authorization", collaborator))
                .andExpect(status().isOk()).andExpect(jsonPath("$.content.length()").value(5)).andReturn();
        List<Long> allPagedIds = new ArrayList<>();
        for (MvcResult pageResult : List.of(page0, page1, page2)) {
            List<?> pageIds = com.jayway.jsonpath.JsonPath.read(
                    pageResult.getResponse().getContentAsString(), "$.content[*].id");
            pageIds.stream().map(Number.class::cast).map(Number::longValue).forEach(allPagedIds::add);
        }
        List<Long> expectedIds = new ArrayList<>(insertedIds);
        Collections.reverse(expectedIds);
        assertThat(allPagedIds).hasSize(25).doesNotHaveDuplicates().containsExactlyElementsOf(expectedIds);
        assertThat(defaultPage.getResponse().getContentAsString()).doesNotContain(otherWallet.toString());
        http.perform(get("/carteiras/me/extrato?page=10&size=10").header("Authorization", collaborator))
                .andExpect(status().isOk()).andExpect(jsonPath("$.content").isEmpty());
        for (String query : List.of("page=-1", "size=0", "size=-5", "page=abc", "size=101", "size=1000")) {
            http.perform(get("/carteiras/me/extrato?" + query).header("Authorization", collaborator))
                    .andExpect(status().isBadRequest())
                    .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON));
        }
        http.perform(get("/carteiras/me/extrato?size=100").header("Authorization", collaborator))
                .andExpect(status().isOk()).andExpect(jsonPath("$.content.length()").value(25));
        http.perform(get("/carteiras/me/extrato?size=1").header("Authorization", collaborator))
                .andExpect(status().isOk()).andExpect(jsonPath("$.content.length()").value(1))
                .andExpect(jsonPath("$.totalPages").value(25));
        http.perform(get("/carteiras/me/saldo").header("Authorization", "Bearer " + tokenFor("RH", RH_ID)))
                .andExpect(status().isForbidden())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON));
        http.perform(get("/carteiras/me/saldo")
                        .header("Authorization", "Bearer " + tokenFor("ESTABELECIMENTO", ESTABLISHMENT_ID)))
                .andExpect(status().isForbidden())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON));
        http.perform(get("/carteiras/me/saldo"))
                .andExpect(status().isUnauthorized())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON));
        http.perform(get("/carteiras/me/extrato").header("Authorization", "Bearer " + tokenFor("RH", RH_ID)))
                .andExpect(status().isForbidden())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON));
        http.perform(get("/carteiras/me/extrato").header("Authorization", "Bearer " + tokenFor("ESTABELECIMENTO", ESTABLISHMENT_ID)))
                .andExpect(status().isForbidden())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON));
        http.perform(get("/carteiras/me/extrato"))
                .andExpect(status().isUnauthorized())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON));
    }

    @Test
    void emptyCollaboratorHasEmptyBalanceAndStatementAndLedgerRowsCannotBeUpdatedOrDeleted() throws Exception {
        UUID emptyCollaboratorId = createCollaborator();
        String token = "Bearer " + tokenFor("COLABORADOR", emptyCollaboratorId);
        http.perform(get("/carteiras/me/saldo").header("Authorization", token))
                .andExpect(status().isOk()).andExpect(jsonPath("$").isEmpty());
        http.perform(get("/carteiras/me/extrato").header("Authorization", token))
                .andExpect(status().isOk()).andExpect(jsonPath("$.content").isEmpty())
                .andExpect(jsonPath("$.totalElements").value(0));

        UUID wallet = createWallet(createCollaborator(), "REFEICAO");
        long entryId = insertLedger(wallet, "CREDITO", 1L, null, Instant.now());
        assertThatThrownBy(() -> jdbc.update("UPDATE lancamento SET valor_centavos = 2 WHERE id = ?", entryId))
                .isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> jdbc.update("DELETE FROM lancamento WHERE id = ?", entryId))
                .isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> jdbc.update("INSERT INTO lancamento (carteira_id, tipo, valor_centavos) "
                + "VALUES (?, 'CREDITO', 0)", wallet)).isInstanceOf(DataAccessException.class);
        assertThat(jdbc.queryForObject("SELECT valor_centavos FROM lancamento WHERE id = ?", Long.class, entryId))
                .isEqualTo(1L);

        int countBeforeTruncate = jdbc.queryForObject("SELECT COUNT(*) FROM lancamento", Integer.class);
        assertThatThrownBy(() -> jdbc.execute("TRUNCATE TABLE lancamento"))
                .isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> jdbc.execute("TRUNCATE TABLE lancamento CASCADE"))
                .isInstanceOf(DataAccessException.class)
                .satisfies(failure -> assertThat(rootCauseMessage(failure)).contains("append-only"));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lancamento", Integer.class))
                .isEqualTo(countBeforeTruncate);
    }

    @Test
    void concurrentRhCreditsDoNotDeadlockAndKeepTheCorrectTotal() throws Exception {
        UUID wallet = createWallet(createCollaborator(), "REFEICAO");
        String bearer = "Bearer " + tokenFor("RH", RH_ID);
        ExecutorService pool = Executors.newFixedThreadPool(10);
        CountDownLatch ready = new CountDownLatch(10);
        CountDownLatch start = new CountDownLatch(1);
        HttpClient client = HttpClient.newHttpClient();
        try {
            List<Callable<Integer>> requests = new ArrayList<>();
            for (int i = 0; i < 10; i++) {
                requests.add(() -> {
                    ready.countDown();
                    if (!start.await(5, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("A barreira de início não foi liberada");
                    }
                    HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port
                                    + "/carteiras/" + wallet + "/creditos"))
                            .header("Authorization", bearer).header("Content-Type", "application/json")
                            .header("Idempotency-Key", UUID.randomUUID().toString())
                            .POST(HttpRequest.BodyPublishers.ofString("{\"valorCentavos\":1}"))
                            .build();
                    return client.send(request, HttpResponse.BodyHandlers.ofString()).statusCode();
                });
            }
            List<Future<Integer>> results = requests.stream().map(pool::submit).toList();
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            for (Future<Integer> result : results) {
                assertThat(result.get()).isEqualTo(201);
            }
        } finally {
            start.countDown();
            pool.shutdownNow();
        }
        // Proves no request deadlocks/returns 500 and the ledger sum is exact; it does not prove lock exclusivity.
        assertThat(balance(wallet)).isEqualTo(10L);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lancamento WHERE carteira_id = ? AND tipo = 'CREDITO'",
                Integer.class, wallet)).isEqualTo(10);
    }

    @Test
    void statementSortsCreatedAtBeforeId() throws Exception {
        UUID ownerId = createCollaborator();
        UUID wallet = createWallet(ownerId, "REFEICAO");
        Instant base = Instant.parse("2026-03-01T00:00:00Z");
        long newerButLowerId = insertLedger(wallet, "CREDITO", 1L, null, base.plusSeconds(10));
        long olderButHigherId = insertLedger(wallet, "CREDITO", 1L, null, base);

        http.perform(get("/carteiras/me/extrato").header("Authorization", "Bearer " + tokenFor("COLABORADOR", ownerId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content[0].id").value(newerButLowerId))
                .andExpect(jsonPath("$.content[1].id").value(olderButHigherId));
    }

    @Test
    void creditLockTimeoutReturnsServiceUnavailableProblemDetail() throws Exception {
        UUID wallet = createWallet(createCollaborator(), "REFEICAO");
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch releaseLock = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        TransactionTemplate transactions = new TransactionTemplate(transactionManager);
        Future<?> lockHolder = pool.submit(() -> transactions.executeWithoutResult(transaction -> {
            jdbc.query("SELECT id FROM carteira WHERE id = ? FOR UPDATE",
                    (result, row) -> result.getObject("id", UUID.class), wallet);
            locked.countDown();
            try {
                releaseLock.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(exception);
            }
        }));
        Future<?> fallbackRelease = pool.submit(() -> {
            try {
                Thread.sleep(10000);
                releaseLock.countDown();
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
            }
        });
        try {
            assertThat(locked.await(5, TimeUnit.SECONDS)).isTrue();
            http.perform(post("/carteiras/{id}/creditos", wallet)
                            .header("Authorization", "Bearer " + tokenFor("RH", RH_ID))
                            .header("Idempotency-Key", UUID.randomUUID().toString())
                            .contentType(MediaType.APPLICATION_JSON).content("{\"valorCentavos\":1}"))
                    .andExpect(status().isServiceUnavailable())
                    .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                    .andExpect(jsonPath("$.status").value(503))
                    .andExpect(jsonPath("$.detail").value("Operação temporariamente ocupada; tente novamente."));
        } finally {
            releaseLock.countDown();
            fallbackRelease.cancel(true);
            lockHolder.get(12, TimeUnit.SECONDS);
            pool.shutdownNow();
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lancamento WHERE carteira_id = ?", Integer.class, wallet))
                .isZero();
    }

    @Test
    void blankOrUnknownProfileReturns401() throws Exception {
        Instant now = Instant.now();
        assertRejected(encode(jwtEncoder, MacAlgorithm.HS256, " ", now, now.plusSeconds(3600), true, true));
        assertRejected(encode(jwtEncoder, MacAlgorithm.HS256, "UNKNOWN", now, now.plusSeconds(3600), true, true));
    }

    @Test
    void localSeedIsRepeatableAndDoesNotOccupyVersionTwo() {
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM app_user WHERE id IN "
                + "('00000000-0000-0000-0000-000000000001', '00000000-0000-0000-0000-000000000002', "
                + "'00000000-0000-0000-0000-000000000003', '00000000-0000-0000-0000-000000000004', "
                + "'00000000-0000-0000-0000-000000000005')", Integer.class)).isEqualTo(5);
        assertThat(jdbc.queryForObject("SELECT categoria FROM estabelecimento WHERE id = "
                + "'00000000-0000-0000-0000-000000000005'", String.class)).isEqualTo("ALIMENTACAO");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM carteira WHERE id IN "
                + "('10000000-0000-0000-0000-000000000001', '10000000-0000-0000-0000-000000000002')",
                Integer.class)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.columns "
                + "WHERE table_name = 'carteira' AND column_name = 'saldo'", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT version FROM flyway_schema_history WHERE description = 'seed local users'",
                String.class)).isNull();
    }

    private ResultActions credit(String bearerToken, UUID walletId, String amountJson) throws Exception {
        return http.perform(post("/carteiras/{id}/creditos", walletId)
                .header("Authorization", "Bearer " + bearerToken)
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"valorCentavos\":" + amountJson + "}"));
    }

    private UUID createWallet(UUID ownerId, String category) {
        UUID walletId = UUID.randomUUID();
        jdbc.update("INSERT INTO carteira (id, colaborador_id, categoria) VALUES (?, ?, ?)",
                walletId, ownerId, category);
        return walletId;
    }

    private UUID createCollaborator() {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO app_user (id, username, password_hash, profile, enabled) "
                        + "VALUES (?, ?, ?, 'COLABORADOR', TRUE)",
                id, "test-" + id + "@example.invalid", "$2a$10$NoqbWqVK.d/rrZbUpI9FAeIDqPKj8EOQsxvF42uHDZ.iinSvdTmNO");
        return id;
    }

    private String rootCauseMessage(Throwable failure) {
        Throwable root = failure;
        while (root.getCause() != null) root = root.getCause();
        return root.getMessage();
    }

    private long insertLedger(UUID walletId, String type, long amount, UUID establishmentId, Instant createdAt) {
        return jdbc.queryForObject("INSERT INTO lancamento "
                        + "(carteira_id, estabelecimento_id, tipo, valor_centavos, criado_em) "
                        + "VALUES (?, ?, ?, ?, ?) RETURNING id",
                Long.class, walletId, establishmentId, type, amount, java.sql.Timestamp.from(createdAt));
    }

    private long balance(UUID walletId) {
        java.math.BigDecimal result = jdbc.queryForObject("SELECT COALESCE(SUM(CASE "
                        + "WHEN tipo IN ('CREDITO', 'ESTORNO') THEN valor_centavos "
                        + "WHEN tipo = 'DEBITO' THEN -valor_centavos ELSE 0 END), 0) "
                        + "FROM lancamento WHERE carteira_id = ?",
                java.math.BigDecimal.class, walletId);
        return result.longValueExact();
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

    private String tokenFor(String profile, UUID userId) {
        Instant now = Instant.now();
        JwtClaimsSet claims = JwtClaimsSet.builder().issuer("beneficios-api")
                .subject("token.test@example.invalid").issuedAt(now).expiresAt(now.plusSeconds(3600))
                .claim("perfil", profile).claim("uid", userId.toString()).build();
        return jwtEncoder.encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(), claims))
                .getTokenValue();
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

    private String signedTokenWithoutUid(Instant now) throws Exception {
        String claims = "{\"iss\":\"beneficios-api\",\"sub\":\"token.test@example.invalid\",\"iat\":"
                + now.getEpochSecond() + ",\"exp\":" + now.plusSeconds(3600).getEpochSecond()
                + ",\"perfil\":\"COLABORADOR\"}";
        JWSObject token = new JWSObject(new JWSHeader(JWSAlgorithm.HS256), new Payload(claims));
        token.sign(new MACSigner(TEST_JWT_SECRET.getBytes(StandardCharsets.UTF_8)));
        return token.serialize();
    }

    private String signedTokenWithUid(String uid, Instant now) throws Exception {
        String claims = "{\"iss\":\"beneficios-api\",\"sub\":\"token.test@example.invalid\",\"iat\":"
                + now.getEpochSecond() + ",\"exp\":" + now.plusSeconds(3600).getEpochSecond()
                + ",\"perfil\":\"COLABORADOR\",\"uid\":\"" + uid + "\"}";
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
