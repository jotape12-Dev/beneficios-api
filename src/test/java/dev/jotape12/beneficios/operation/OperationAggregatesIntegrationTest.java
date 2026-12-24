package dev.jotape12.beneficios.operation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import dev.jotape12.beneficios.attempt.AttemptEventType;
import dev.jotape12.beneficios.attempt.AttemptReason;
import dev.jotape12.beneficios.attempt.AttemptRecorder;
import dev.jotape12.beneficios.attempt.AttemptRecorder.NewAttempt;
import dev.jotape12.beneficios.attempt.AttemptStatus;
import dev.jotape12.beneficios.user.UserProfile;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Testcontainers
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("local")
@Import(OperationAggregatesIntegrationTest.FixedClockConfiguration.class)
class OperationAggregatesIntegrationTest {
    private static final String TOKEN = "token-ficticio-de-servico-com-32-bytes";
    private static final String HEADER = "X-Operacao-Token";
    /** 24/12/2026, 15:30 em São Paulo: a última hora fechada começa às 14:00 (17:00Z). */
    private static final Instant NOW = Instant.parse("2026-12-24T18:30:00Z");
    private static final List<String> COUNTS = List.of("approvals", "personalDeclines", "categoryDeclines",
            "pendingOrExpiredCount", "unknownCauses");

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("DB_URL", POSTGRES::getJdbcUrl);
        registry.add("DB_USERNAME", POSTGRES::getUsername);
        registry.add("DB_PASSWORD", POSTGRES::getPassword);
        registry.add("JWT_SECRET", () -> "test-only-secret-with-at-least-48-bytes-long-for-hmac");
        registry.add("COMPRA_OTP_KEY", () -> "test-only-otp-secret-different-and-at-least-32-bytes");
        registry.add("OPERACAO_TOKEN", () -> TOKEN);
    }

    static final class FixedClock extends Clock {
        private volatile Instant now = NOW;
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
        void set(String instant) { now = Instant.parse(instant); }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class FixedClockConfiguration {
        @Bean
        @Primary
        FixedClock fixedClock() { return new FixedClock(); }
    }

    @Autowired MockMvc http;
    @Autowired JdbcTemplate jdbc;
    @Autowired JsonMapper json;
    @Autowired AttemptRecorder recorder;
    @Autowired JwtEncoder jwtEncoder;
    @Autowired FixedClock clock;

    private UUID owner;
    private UUID wallet;
    private UUID merchant;

    @BeforeEach
    void createOwnMerchantAndWallet() {
        clock.set(NOW.toString());
        owner = user("COLABORADOR");
        wallet = UUID.randomUUID();
        jdbc.update("INSERT INTO carteira (id, colaborador_id, categoria) VALUES (?, ?, 'REFEICAO')", wallet, owner);
        merchant = merchant();
    }

    @Test
    void windowWithOneToFourEventsIsSuppressedAndFiveIsPublished() throws Exception {
        decline("2026-12-24T12:10:00Z", 4, AttemptReason.CATEGORY_MISMATCH);
        decline("2026-12-24T13:10:00Z", 5, AttemptReason.CATEGORY_MISMATCH);

        JsonNode hidden = window("2026-12-24", "2026-12-24T12:00:00Z");
        assertThat(hidden.get("suppressedBelowMinDisclosure").asBoolean()).isTrue();
        for (String field : COUNTS) assertThat(hidden.get(field).isNull()).as(field).isTrue();

        JsonNode shown = window("2026-12-24", "2026-12-24T13:00:00Z");
        assertThat(shown.get("suppressedBelowMinDisclosure").asBoolean()).isFalse();
        assertCounts(shown, 0, 0, 5, 0, 0);

        JsonNode empty = window("2026-12-24", "2026-12-24T11:00:00Z");
        assertThat(empty.get("suppressedBelowMinDisclosure").asBoolean()).isFalse();
        assertCounts(empty, 0, 0, 0, 0, 0);
    }

    @Test
    void suppressedRowDoesNotDependOnHowManyEventsItHides() throws Exception {
        decline("2026-12-24T12:10:00Z", 1, AttemptReason.CATEGORY_MISMATCH);
        String one = window("2026-12-24", "2026-12-24T12:00:00Z").toString();
        decline("2026-12-24T12:20:00Z", 3, AttemptReason.INSUFFICIENT_FUNDS);
        assertThat(window("2026-12-24", "2026-12-24T12:00:00Z").toString()).isEqualTo(one);
    }

    @Test
    void eachAttemptCountsOnceInItsOwnColumn() throws Exception {
        approve("2026-12-24T12:01:00Z");
        approve("2026-12-24T12:02:00Z");
        decline("2026-12-24T12:03:00Z", 1, AttemptReason.INSUFFICIENT_FUNDS);
        decline("2026-12-24T12:04:00Z", 3, AttemptReason.CATEGORY_MISMATCH);
        decline("2026-12-24T12:05:00Z", 1, AttemptReason.PENDING_LIMIT_REACHED);
        pending("2026-12-24T12:06:00Z");
        UUID confirmed = pending("2026-12-24T12:07:00Z");
        event(confirmed, AttemptEventType.CONFIRMATION_FAILED, AttemptStatus.PENDING_CONFIRMATION, "2026-12-24T12:08:00Z");
        event(confirmed, AttemptEventType.CONFIRMED, AttemptStatus.APPROVED, "2026-12-24T12:09:00Z");

        assertCounts(window("2026-12-24", "2026-12-24T12:00:00Z"), 3, 1, 3, 1, 1);
    }

    /** Se a janela mudasse depois de publicada, a diferença entre duas consultas revelaria um evento isolado. */
    @Test
    void closedWindowDoesNotChangeWithLaterConfirmationExpiryOrReversal() throws Exception {
        UUID reversed = approve("2026-12-24T12:50:00Z");
        UUID reversedInTheHour = approve("2026-12-24T12:51:00Z");
        event(reversedInTheHour, AttemptEventType.REVERSED, AttemptStatus.REVERSED, "2026-12-24T12:52:00Z");
        decline("2026-12-24T12:53:00Z", 1, AttemptReason.CATEGORY_MISMATCH);
        UUID confirmedLater = pending("2026-12-24T12:58:00Z");
        UUID expiredLater = pending("2026-12-24T12:59:00Z");
        String published = window("2026-12-24", "2026-12-24T12:00:00Z").toString();
        assertCounts(window("2026-12-24", "2026-12-24T12:00:00Z"), 2, 0, 1, 2, 0);

        event(confirmedLater, AttemptEventType.CONFIRMED, AttemptStatus.APPROVED, "2026-12-24T13:00:00Z");
        event(expiredLater, AttemptEventType.EXPIRED, AttemptStatus.EXPIRED, "2026-12-24T13:05:00Z");
        event(reversed, AttemptEventType.REVERSED, AttemptStatus.REVERSED, "2026-12-24T13:06:00Z");

        assertThat(window("2026-12-24", "2026-12-24T12:00:00Z").toString()).isEqualTo(published);
        assertCounts(window("2026-12-24", "2026-12-24T13:00:00Z"), 0, 0, 0, 0, 0);
    }

    @Test
    void hourAndDayBoundariesFollowSaoPaulo() throws Exception {
        decline("2026-12-23T02:59:59.999999Z", 5, AttemptReason.CATEGORY_MISMATCH);
        decline("2026-12-23T03:00:00Z", 6, AttemptReason.CATEGORY_MISMATCH);
        decline("2026-12-23T03:59:59.999999Z", 1, AttemptReason.CATEGORY_MISMATCH);
        decline("2026-12-23T04:00:00Z", 8, AttemptReason.CATEGORY_MISMATCH);
        decline("2026-12-24T02:59:59.999999Z", 9, AttemptReason.CATEGORY_MISMATCH);
        decline("2026-12-24T03:00:00Z", 10, AttemptReason.CATEGORY_MISMATCH);

        List<JsonNode> day = windows("2026-12-23");
        assertThat(day).hasSize(24);
        assertThat(day.get(0).get("windowStartUtc").asString()).isEqualTo("2026-12-23T03:00:00Z");
        assertThat(day.get(0).get("windowEndUtc").asString()).isEqualTo("2026-12-23T04:00:00Z");
        assertThat(day.get(23).get("windowEndUtc").asString()).isEqualTo("2026-12-24T03:00:00Z");
        assertThat(day.get(0).get("categoryDeclines").asInt()).isEqualTo(7);
        assertThat(day.get(1).get("categoryDeclines").asInt()).isEqualTo(8);
        assertThat(day.get(23).get("categoryDeclines").asInt()).isEqualTo(9);
        assertThat(windows("2026-12-22").get(23).get("categoryDeclines").asInt()).isEqualTo(5);
        assertThat(windows("2026-12-24").get(0).get("categoryDeclines").asInt()).isEqualTo(10);
    }

    @Test
    void dayWithClockChangeHasItsRealNumberOfHours() throws Exception {
        assertThat(windows("2018-11-04")).hasSize(23); // início do último horário de verão
        assertThat(windows("2019-02-16")).hasSize(25); // fim
    }

    @Test
    void onlyClosedHoursAppear() throws Exception {
        decline("2026-12-24T18:10:00Z", 6, AttemptReason.CATEGORY_MISMATCH);
        assertThat(lastStart("2026-12-24")).isEqualTo("2026-12-24T17:00:00Z");
        clock.set("2026-12-24T19:00:59.999Z");
        assertThat(lastStart("2026-12-24")).isEqualTo("2026-12-24T17:00:00Z");
        clock.set("2026-12-24T19:01:00Z");
        assertThat(lastStart("2026-12-24")).isEqualTo("2026-12-24T18:00:00Z");
        assertThat(windows("2026-12-25")).isEmpty();
        clock.set("2026-12-24T03:00:30Z");
        assertThat(windows("2026-12-24")).isEmpty();
    }

    @Test
    void currentHourAppearsOnlyWhenEnabledAndIsMarkedPartial() throws Exception {
        decline("2026-12-24T18:10:00Z", 6, AttemptReason.CATEGORY_MISMATCH);
        OperationAggregateService enabled = new OperationAggregateService(jdbc, clock, true);
        List<OperationWindow> rows = enabled.day(LocalDate.parse("2026-12-24")).windows().stream()
                .filter(row -> row.merchantId().equals(merchant)).toList();
        OperationWindow last = rows.get(rows.size() - 1);
        assertThat(last.windowStartUtc()).isEqualTo(Instant.parse("2026-12-24T18:00:00Z"));
        assertThat(last.partial()).isTrue();
        assertThat(last.dataCoverageRatio()).isEqualTo(0.5);
        assertThat(last.categoryDeclines()).isEqualTo(6);
        assertThat(rows.stream().filter(OperationWindow::partial)).hasSize(1);
        assertThat(windows("2026-12-24")).noneMatch(row -> row.get("partial").asBoolean());
    }

    @Test
    void technicalFailureIsDeclaredAsNotMeasuredInsteadOfZero() throws Exception {
        for (JsonNode row : windows("2026-12-23")) {
            for (String field : List.of("confirmedTechnicalFailures", "operationalEligibleAttempts")) {
                assertThat(row.has(field)).as(field + " presente").isTrue();
                assertThat(row.get(field).isNull()).as(field + " nulo").isTrue();
            }
            assertThat(row.get("notMeasured").toString())
                    .isEqualTo("[\"confirmedTechnicalFailures\",\"operationalEligibleAttempts\"]");
            assertThat(row.get("dataCoverageRatio").asDouble()).isEqualTo(1.0);
        }
    }

    @Test
    void responseHasOnlyTheContractFieldsAndNoPersonalData() throws Exception {
        UUID attempt = approve("2026-12-24T12:01:00Z");
        decline("2026-12-24T12:03:00Z", 5, AttemptReason.INSUFFICIENT_FUNDS);
        String body = call("2026-12-24");
        assertThat(body).contains(merchant.toString())
                .doesNotContain(owner.toString(), wallet.toString(), attempt.toString(), "4321", "example.invalid");
        assertThat(json.readTree(body).propertyNames()).containsExactlyInAnyOrder("day", "timezone", "generatedAtUtc", "windows");
        for (JsonNode row : json.readTree(body).get("windows")) {
            assertThat(row.propertyNames()).containsExactlyInAnyOrder("source", "merchantId", "category", "windowStartUtc",
                    "windowEndUtc", "timezone", "partial", "approvals", "confirmedTechnicalFailures",
                    "operationalEligibleAttempts", "personalDeclines", "categoryDeclines", "pendingOrExpiredCount",
                    "unknownCauses", "dataCoverageRatio", "minDisclosureThreshold", "suppressedBelowMinDisclosure",
                    "notMeasured");
        }
        JsonNode row = window("2026-12-24", "2026-12-24T12:00:00Z");
        assertThat(row.get("category").asString()).isEqualTo("REFEICAO");
        assertThat(row.get("timezone").asString()).isEqualTo("America/Sao_Paulo");
        assertThat(row.get("source").asString()).isEqualTo("JAVA");
    }

    @Test
    void onlyTheServiceTokenGivesAccess() throws Exception {
        for (String wrong : new String[] {"", "errado", TOKEN + "x"}) {
            http.perform(get("/operacao/agregados").param("dia", "2026-12-24").header(HEADER, wrong))
                    .andExpect(status().isUnauthorized());
        }
        for (UserProfile profile : UserProfile.values()) {
            http.perform(get("/operacao/agregados").param("dia", "2026-12-24").header("Authorization", bearer(profile)))
                    .andExpect(status().isUnauthorized())
                    .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON));
        }
        http.perform(get("/operacao/agregados").param("dia", "2026-12-24").header("Authorization", "Bearer " + TOKEN))
                .andExpect(status().isUnauthorized());
        http.perform(get("/operacao/agregados").param("dia", "2026-12-24").param(HEADER, TOKEN))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void serviceTokenDoesNotOpenOtherRoutes() throws Exception {
        for (String path : List.of("/carteiras/me/tentativas", "/estabelecimentos/me/vendas", "/operacao/outra")) {
            http.perform(get(path).header(HEADER, TOKEN)).andExpect(status().isUnauthorized());
        }
    }

    @Test
    void invalidDayIsRefused() throws Exception {
        for (String day : List.of("", "24/12/2026", "2026-02-30", "2026-12-24T00:00:00Z", "+999999999-12-31", "-0001-01-01")) {
            http.perform(get("/operacao/agregados").param("dia", day).header(HEADER, TOKEN)).andExpect(status().isBadRequest());
        }
        http.perform(get("/operacao/agregados").header(HEADER, TOKEN)).andExpect(status().isBadRequest());
    }

    private void assertCounts(JsonNode row, int approvals, int personal, int category, int pending, int unknown) {
        assertThat(COUNTS.stream().map(field -> row.get(field).asInt(-1)).toList())
                .containsExactly(approvals, personal, category, pending, unknown);
    }

    private String call(String day) throws Exception {
        return http.perform(get("/operacao/agregados").param("dia", day).header(HEADER, TOKEN))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
    }

    private List<JsonNode> windows(String day) throws Exception {
        List<JsonNode> rows = new ArrayList<>();
        for (JsonNode row : json.readTree(call(day)).get("windows")) {
            if (row.get("merchantId").asString().equals(merchant.toString())) rows.add(row);
        }
        return rows;
    }

    private JsonNode window(String day, String start) throws Exception {
        return windows(day).stream().filter(row -> row.get("windowStartUtc").asString().equals(start)).findFirst().orElseThrow();
    }

    private String lastStart(String day) throws Exception {
        List<JsonNode> rows = windows(day);
        return rows.get(rows.size() - 1).get("windowStartUtc").asString();
    }

    private UUID approve(String at) {
        return attempt(at, AttemptStatus.APPROVED, null, AttemptEventType.DECIDED);
    }

    private void decline(String at, int times, AttemptReason reason) {
        for (int i = 0; i < times; i++) attempt(at, AttemptStatus.DECLINED, reason, AttemptEventType.DECIDED);
    }

    private UUID pending(String at) {
        return attempt(at, AttemptStatus.PENDING_CONFIRMATION, null, AttemptEventType.PENDING_CREATED);
    }

    private UUID attempt(String at, AttemptStatus status, AttemptReason reason, AttemptEventType type) {
        return recorder.recordDecision(new NewAttempt(merchant, wallet, owner, 4321, "REFEICAO", "REFEICAO", status, reason,
                type, null, null, null, Instant.parse(at)));
    }

    private void event(UUID attempt, AttemptEventType type, AttemptStatus status, String at) {
        recorder.appendEvent(attempt, type, status, null, null, status, null, null, null, Instant.parse(at));
    }

    private UUID merchant() {
        UUID id = user("ESTABELECIMENTO");
        jdbc.update("INSERT INTO estabelecimento (id, categoria) VALUES (?, 'REFEICAO')", id);
        return id;
    }

    private UUID user(String profile) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO app_user (id, username, password_hash, profile, enabled) VALUES (?, ?, 'x', ?, TRUE)",
                id, id + "@example.invalid", profile);
        return id;
    }

    private String bearer(UserProfile profile) {
        Instant now = Instant.now();
        JwtClaimsSet claims = JwtClaimsSet.builder().issuer("beneficios-api").subject("operacao-test@example.invalid")
                .issuedAt(now).expiresAt(now.plusSeconds(600)).claim("perfil", profile.name()).claim("uid", owner.toString()).build();
        return "Bearer " + jwtEncoder.encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(), claims))
                .getTokenValue();
    }
}
