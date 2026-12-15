package dev.jotape12.beneficios.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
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
@ExtendWith(OutputCaptureExtension.class)
@org.springframework.context.annotation.Import(MutableClockConfiguration.class)
class RefreshTokenIntegrationTest {
    private static final String USERNAME = "colaborador.demo@example.invalid";
    private static final String GENERIC_DETAIL = "Refresh token inválido ou expirado";

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("DB_URL", POSTGRES::getJdbcUrl);
        registry.add("DB_USERNAME", POSTGRES::getUsername);
        registry.add("DB_PASSWORD", POSTGRES::getPassword);
        registry.add("JWT_SECRET", () -> "test-only-secret-with-at-least-48-bytes-long-for-hmac");
        registry.add("COMPRA_OTP_KEY", () -> "test-only-otp-secret-different-and-at-least-32-bytes");
        registry.add("app.jwt.refresh-ttl", () -> "PT1H");
        registry.add("app.jwt.refresh-absolute-ttl", () -> "PT90M");
    }

    @Autowired MockMvc http;
    @Autowired JdbcTemplate jdbc;
    @Autowired MutableClockConfiguration.MutableClock clock;
    @Autowired org.springframework.security.oauth2.jwt.JwtDecoder jwtDecoder;
    @Autowired org.springframework.security.oauth2.jwt.JwtEncoder jwtEncoder;

    @org.junit.jupiter.api.BeforeEach
    void resetClock() { clock.reset(); }

    record Tokens(String access, String refresh, String body) { }

    private Tokens login() throws Exception {
        MvcResult result = http.perform(post("/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + USERNAME + "\",\"password\":\"password\"}"))
                .andExpect(status().isOk()).andReturn();
        return tokens(result);
    }

    private Tokens tokens(MvcResult result) throws Exception {
        String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        return new Tokens(field(body, "accessToken"), field(body, "refreshToken"), body);
    }

    private static String field(String body, String name) {
        Matcher m = Pattern.compile("\"" + name + "\":\"([^\"]+)\"").matcher(body);
        assertThat(m.find()).as(name).isTrue();
        return m.group(1);
    }

    private MvcResult refresh(String refreshToken, int expectedStatus) throws Exception {
        return http.perform(post("/auth/refresh").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"refreshToken\":\"" + refreshToken + "\"}"))
                .andExpect(status().is(expectedStatus)).andReturn();
    }

    private static String sha256(String value) throws Exception {
        return java.util.HexFormat.of().formatHex(
                java.security.MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void loginAddsRefreshFieldsAndKeepsExistingOnes() throws Exception {
        Tokens t = login();
        assertThat(t.body()).contains("\"tokenType\":\"Bearer\"", "\"expiresAt\"", "\"refreshExpiresAt\"");
        Instant refreshExpires = Instant.parse(field(t.body(), "refreshExpiresAt"));
        assertThat(refreshExpires).isAfter(Instant.now().plusSeconds(3500)).isBefore(Instant.now().plusSeconds(3700));
        assertThat(t.refresh()).hasSize(43).matches("[A-Za-z0-9_-]+");
    }

    @Test
    void happyRotationIssuesNewPairAndInvalidatesOldRefresh() throws Exception {
        Tokens first = login();
        MvcResult rotated = refresh(first.refresh(), 200);
        Tokens second = tokens(rotated);
        assertThat(second.refresh()).isNotEqualTo(first.refresh());
        http.perform(get("/carteiras/me/saldo").header("Authorization", "Bearer " + second.access()))
                .andExpect(status().isOk());
        refresh(first.refresh(), 401);
        // mesma família: o antigo aponta para o novo
        Integer replaced = jdbc.queryForObject(
                "SELECT count(*) FROM refresh_token WHERE token_hash = ? AND substituido_por IS NOT NULL",
                Integer.class, sha256(first.refresh()));
        assertThat(replaced).isEqualTo(1);
    }

    @Test
    void accessInFlightRemainsValidAfterRotation() throws Exception {
        Tokens first = login();
        refresh(first.refresh(), 200);
        http.perform(get("/carteiras/me/saldo").header("Authorization", "Bearer " + first.access()))
                .andExpect(status().isOk());
    }

    @Test
    void expiredUnknownAndMalformedRefreshReturnIdenticalProblem() throws Exception {
        Tokens t = login();
        clock.advance(java.time.Duration.ofMinutes(61)); // além do refresh-ttl (1h), sem sleep
        String expired = refresh(t.refresh(), 401).getResponse().getContentAsString(StandardCharsets.UTF_8);
        String unknown = refresh("desconhecido-" + UUID.randomUUID(), 401).getResponse()
                .getContentAsString(StandardCharsets.UTF_8);
        assertThat(expired).isEqualTo(unknown).contains(GENERIC_DETAIL, "\"status\":401");
    }

    @Test
    void reuseRevokesWholeFamilyIncludingNewPairAndPersistsAfterTheErrorResponse() throws Exception {
        Tokens first = login();
        Tokens second = tokens(refresh(first.refresh(), 200));
        String reuse = refresh(first.refresh(), 401).getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(reuse).contains(GENERIC_DETAIL);
        // D1: a revogação foi confirmada mesmo com a resposta 401
        Integer active = jdbc.queryForObject("""
                SELECT count(*) FROM refresh_token
                WHERE familia_id = (SELECT familia_id FROM refresh_token WHERE token_hash = ?) AND revogado_em IS NULL
                """, Integer.class, sha256(second.refresh()));
        assertThat(active).isZero();
        refresh(second.refresh(), 401);
    }

    @Test
    void concurrentRefreshWithSameTokenYieldsExactlyOneSuccess() throws Exception {
        Tokens t = login();
        int n = 8;
        ExecutorService pool = Executors.newFixedThreadPool(n);
        CountDownLatch ready = new CountDownLatch(n);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<Integer>> results = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            results.add(pool.submit(() -> {
                ready.countDown();
                go.await();
                return http.perform(post("/auth/refresh").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"refreshToken\":\"" + t.refresh() + "\"}")).andReturn().getResponse().getStatus();
            }));
        }
        ready.await();
        go.countDown();
        int ok = 0, denied = 0;
        for (Future<Integer> f : results) {
            int code = f.get(30, TimeUnit.SECONDS);
            if (code == 200) ok++; else if (code == 401) denied++;
        }
        pool.shutdown();
        assertThat(ok).isEqualTo(1);
        assertThat(denied).isEqualTo(n - 1);
        // PA2: colisão conservadora documentada: as perdedoras são reuso e revogam a família inteira,
        // inclusive o par novo da vencedora.
        assertThat(activeInFamilyOf(t.refresh())).isZero();
    }

    private int activeInFamilyOf(String refreshToken) throws Exception {
        return jdbc.queryForObject("""
                SELECT count(*) FROM refresh_token
                WHERE familia_id = (SELECT familia_id FROM refresh_token WHERE token_hash = ?) AND revogado_em IS NULL
                """, Integer.class, sha256(refreshToken));
    }

    /** Executa duas requisições ao mesmo tempo (latch) e devolve os status. */
    private int[] concurrently(String pathA, String tokenA, String pathB, String tokenB) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);
        Future<Integer> a = pool.submit(() -> { ready.countDown(); go.await(); return postToken(pathA, tokenA); });
        Future<Integer> b = pool.submit(() -> { ready.countDown(); go.await(); return postToken(pathB, tokenB); });
        ready.await();
        go.countDown();
        int[] result = {a.get(30, TimeUnit.SECONDS), b.get(30, TimeUnit.SECONDS)};
        pool.shutdown();
        return result;
    }

    private int postToken(String path, String token) throws Exception {
        return http.perform(post(path).contentType(MediaType.APPLICATION_JSON)
                .content("{\"refreshToken\":\"" + token + "\"}")).andReturn().getResponse().getStatus();
    }

    /** AD22: logout × refresh concorrentes da mesma família nunca deixam um par ativo. */
    @Test
    void concurrentLogoutAndRefreshLeaveNoActiveToken() throws Exception {
        for (int round = 0; round < 15; round++) {
            Tokens t = login();
            int[] codes = concurrently("/auth/logout", t.refresh(), "/auth/refresh", t.refresh());
            assertThat(codes[0]).isEqualTo(204);
            assertThat(codes[1]).isIn(200, 401);
            assertThat(activeInFamilyOf(t.refresh())).as("rodada %d", round).isZero();
        }
    }

    /** AD22: reuso de T1 × refresh de T2 concorrentes nunca deixam T3 ativo. */
    @Test
    void concurrentReuseOfOldTokenAndRefreshOfCurrentLeaveNoActiveToken() throws Exception {
        for (int round = 0; round < 15; round++) {
            Tokens first = login();
            Tokens second = tokens(refresh(first.refresh(), 200));
            int[] codes = concurrently("/auth/refresh", first.refresh(), "/auth/refresh", second.refresh());
            assertThat(codes[0]).isEqualTo(401);
            assertThat(codes[1]).isIn(200, 401);
            assertThat(activeInFamilyOf(first.refresh())).as("rodada %d", round).isZero();
        }
    }

    /** PA3: logout com um token antigo (já rotacionado) revoga a família. */
    @Test
    void logoutWithAlreadyRotatedTokenRevokesFamily() throws Exception {
        Tokens first = login();
        Tokens second = tokens(refresh(first.refresh(), 200));
        assertThat(postToken("/auth/logout", first.refresh())).isEqualTo(204);
        refresh(second.refresh(), 401);
        assertThat(activeInFamilyOf(second.refresh())).isZero();
    }

    /** PA4: a exceção de /auth/** é só para /auth; as demais rotas continuam validando o Bearer. */
    @Test
    void bearerOnOtherRoutesIsStillValidated() throws Exception {
        http.perform(get("/carteiras/me/saldo").header("Authorization", "Bearer lixo.sem.sentido"))
                .andExpect(status().isUnauthorized());
        http.perform(get("/carteiras/me/saldo")).andExpect(status().isUnauthorized());
    }

    /** PA5: refreshToken acima de 128 caracteres é erro de validação (400). */
    @Test
    void refreshTokenLongerThan128CharsIsBadRequest() throws Exception {
        String tooLong = "a".repeat(129);
        assertThat(postToken("/auth/refresh", tooLong)).isEqualTo(400);
        assertThat(postToken("/auth/logout", tooLong)).isEqualTo(400);
        assertThat(postToken("/auth/refresh", "a".repeat(128))).isEqualTo(401);
    }

    @Test
    void logoutIsIdempotentRevokesFamilyAndNeverRevealsExistence() throws Exception {
        Tokens first = login();
        Tokens second = tokens(refresh(first.refresh(), 200));
        for (String token : List.of(second.refresh(), second.refresh(), "token-que-nao-existe")) {
            http.perform(post("/auth/logout").contentType(MediaType.APPLICATION_JSON)
                            .content("{\"refreshToken\":\"" + token + "\"}"))
                    .andExpect(status().isNoContent());
        }
        refresh(second.refresh(), 401);
    }

    @Test
    void missingOrBlankBodyFollowsProjectValidation() throws Exception {
        for (String path : List.of("/auth/refresh", "/auth/logout")) {
            http.perform(post(path).contentType(MediaType.APPLICATION_JSON).content("{}"))
                    .andExpect(status().isBadRequest());
            http.perform(post(path).contentType(MediaType.APPLICATION_JSON).content("{\"refreshToken\":\" \"}"))
                    .andExpect(status().isBadRequest());
        }
    }

    @Test
    void databaseStoresOnlyTheSha256HashNeverTheReturnedValue() throws Exception {
        Tokens t = login();
        String row = jdbc.queryForObject(
                "SELECT row_to_json(r)::text FROM refresh_token r WHERE token_hash = ?", String.class, sha256(t.refresh()));
        assertThat(row).doesNotContain(t.refresh()).contains(sha256(t.refresh()));
        String all = jdbc.queryForObject("SELECT string_agg(row_to_json(r)::text, ' ') FROM refresh_token r", String.class);
        assertThat(all).doesNotContain(t.refresh());
    }

    @Test
    void tokensNeverAppearInLogsOrToString(CapturedOutput output) throws Exception {
        Tokens first = login();
        Tokens second = tokens(refresh(first.refresh(), 200));
        refresh(first.refresh(), 401);
        assertThat(output.getAll()).doesNotContain(first.refresh(), second.refresh(), first.access(), second.access());
        LoginResponse response = new LoginResponse(second.access(), "Bearer", Instant.now(), second.refresh(), Instant.now());
        assertThat(response.toString()).doesNotContain(second.access(), second.refresh());
        assertThat(new RefreshTokenRequest(second.refresh()).toString()).doesNotContain(second.refresh());
        assertThat(new RefreshTokenService.Rotated(UUID.randomUUID(), "u", dev.jotape12.beneficios.user.UserProfile.RH,
                second.refresh(), Instant.now()).toString()).doesNotContain(second.refresh());
        assertThat(new RefreshTokenService.Issued(second.refresh(), Instant.now()).toString()).doesNotContain(second.refresh());
    }

    @Test
    void disabledUserCannotRotateAndFamilyIsRevoked() throws Exception {
        Tokens t = login();
        jdbc.update("UPDATE app_user SET enabled = false WHERE username = ?", USERNAME);
        try {
            refresh(t.refresh(), 401);
        } finally {
            jdbc.update("UPDATE app_user SET enabled = true WHERE username = ?", USERNAME);
        }
        Integer active = jdbc.queryForObject("""
                SELECT count(*) FROM refresh_token
                WHERE familia_id = (SELECT familia_id FROM refresh_token WHERE token_hash = ?) AND revogado_em IS NULL
                """, Integer.class, sha256(t.refresh()));
        assertThat(active).isZero();
    }

    @Test
    void authRoutesIgnoreExpiredOrGarbageBearerHeader() throws Exception {
        Instant past = Instant.now().minusSeconds(7200);
        String expiredBearer = jwtEncoder.encode(org.springframework.security.oauth2.jwt.JwtEncoderParameters.from(
                org.springframework.security.oauth2.jwt.JwsHeader.with(
                        org.springframework.security.oauth2.jose.jws.MacAlgorithm.HS256).build(),
                org.springframework.security.oauth2.jwt.JwtClaimsSet.builder().issuer("beneficios-api")
                        .issuedAt(past).expiresAt(past.plusSeconds(60)).subject("x").claim("perfil", "COLABORADOR")
                        .claim("uid", "00000000-0000-0000-0000-000000000002").build())).getTokenValue();
        for (String bearer : List.of(expiredBearer, "lixo.sem.sentido", "nem-jwt")) {
            http.perform(post("/auth/login").header("Authorization", "Bearer " + bearer)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"username\":\"" + USERNAME + "\",\"password\":\"password\"}"))
                    .andExpect(status().isOk());
            Tokens t = login();
            http.perform(post("/auth/refresh").header("Authorization", "Bearer " + bearer)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"refreshToken\":\"" + t.refresh() + "\"}"))
                    .andExpect(status().isOk());
            http.perform(post("/auth/logout").header("Authorization", "Bearer " + bearer)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"refreshToken\":\"" + t.refresh() + "\"}"))
                    .andExpect(status().isNoContent());
        }
    }

    @Test
    void familyAbsoluteTtlCapsRotation() throws Exception {
        Tokens first = login(); // refresh-ttl 1h, teto absoluto 90 min
        clock.advance(java.time.Duration.ofMinutes(50));
        Tokens second = tokens(refresh(first.refresh(), 200));
        // expira_em = min(agora+1h = 110min, teto 90min) = teto
        Integer capped = jdbc.queryForObject(
                "SELECT count(*) FROM refresh_token WHERE token_hash = ? AND expira_em = familia_expira_em",
                Integer.class, sha256(second.refresh()));
        assertThat(capped).isEqualTo(1);
        assertThat(Instant.parse(field(second.body(), "refreshExpiresAt")))
                .isEqualTo(clock.instant().plus(java.time.Duration.ofMinutes(40)).truncatedTo(java.time.temporal.ChronoUnit.MICROS));
        clock.advance(java.time.Duration.ofMinutes(41)); // 91 min desde a raiz
        refresh(second.refresh(), 401);
    }

    @Test
    void profileAndUserAreReadFromDatabaseOnRefreshNotFromOldToken() throws Exception {
        Tokens t = login();
        jdbc.update("UPDATE app_user SET profile = 'RH' WHERE username = ?", USERNAME);
        try {
            Tokens rotated = tokens(refresh(t.refresh(), 200));
            assertThat(jwtDecoder.decode(rotated.access()).getClaimAsString("perfil")).isEqualTo("RH");
        } finally {
            jdbc.update("UPDATE app_user SET profile = 'COLABORADOR' WHERE username = ?", USERNAME);
        }
    }
}
