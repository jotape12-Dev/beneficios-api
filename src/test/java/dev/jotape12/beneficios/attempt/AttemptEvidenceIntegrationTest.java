package dev.jotape12.beneficios.attempt;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import dev.jotape12.beneficios.purchase.OtpCodeGenerator;
import dev.jotape12.beneficios.user.UserProfile;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessException;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Aceite M1 (docs/discovery-java.md §6.6) com PostgreSQL real. */
@Testcontainers
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("local")
@Import(AttemptTestSupport.MutableClockConfig.class)
class AttemptEvidenceIntegrationTest {
    private static final String REJECTED = "Compra incompatível com a categoria ou saldo disponível";

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("DB_URL", POSTGRES::getJdbcUrl);
        registry.add("DB_USERNAME", POSTGRES::getUsername);
        registry.add("DB_PASSWORD", POSTGRES::getPassword);
        registry.add("JWT_SECRET", () -> AttemptTestSupport.JWT_SECRET);
        registry.add("COMPRA_OTP_KEY", () -> AttemptTestSupport.OTP_KEY);
        registry.add("app.wallet.lock-timeout", () -> "3s");
        registry.add("app.compra.otp-limite-centavos", () -> "20000");
        registry.add("app.compra.otp-ttl", () -> "PT5M");
        registry.add("spring.datasource.hikari.maximum-pool-size", () -> "40");
    }

    @Autowired MockMvc http;
    @Autowired JdbcTemplate jdbc;
    @Autowired JwtEncoder jwtEncoder;
    @Autowired JsonMapper json;
    @Autowired OtpCodeGenerator otp;
    @Autowired AttemptEvidenceMetrics metrics;
    @Autowired AttemptTestSupport.MutableClock clock;
    @Autowired PlatformTransactionManager transactionManager;

    private AttemptTestSupport t;
    private UUID owner;
    private UUID meal;       // carteira REFEICAO do titular
    private UUID mealShop;   // estabelecimento REFEICAO
    private UUID foodShop;   // estabelecimento ALIMENTACAO

    @BeforeEach
    void setUp() {
        clock.reset();
        t = new AttemptTestSupport(http, jdbc, jwtEncoder);
        owner = t.collaborator();
        meal = t.wallet(owner, "REFEICAO");
        mealShop = t.establishment("REFEICAO");
        foodShop = t.establishment("ALIMENTACAO");
    }

    @Test
    void declinesAreQueryableWithoutDebitAndKeepTheSame422() throws Exception {
        t.credit(meal, 5_000);
        t.purchase(mealShop, "k-balance", meal, 8_200).andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.detail").value(REJECTED));
        clock.advance(Duration.ofSeconds(1)); // ordem estável: ocorrido_em DESC
        t.purchase(foodShop, "k-category", meal, 100).andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.detail").value(REJECTED));

        assertThat(t.debits(meal)).isZero();
        assertThat(t.balance(meal)).isEqualTo(5_000);
        assertThat(t.attempts(meal)).isEqualTo(2);

        JsonNode page = body(t.listAttempts(owner, null).andExpect(status().isOk()).andReturn());
        assertThat(page.path("items").size()).isEqualTo(2);
        JsonNode category = page.path("items").get(0); // mais recente primeiro
        assertThat(category.path("status").asString()).isEqualTo("DECLINED");
        assertThat(category.path("reasonCode").asString()).isEqualTo("CATEGORY_MISMATCH");
        assertThat(category.path("walletCategory").asString()).isEqualTo("REFEICAO");
        assertThat(category.path("acceptedCategory").asString()).isEqualTo("ALIMENTACAO");
        assertThat(category.path("merchantId").asString()).isEqualTo(foodShop.toString());

        JsonNode balanceDetail = body(t.attempt(owner, page.path("items").get(1).path("attemptId").asString())
                .andExpect(status().isOk()).andReturn());
        assertThat(balanceDetail.path("reasonCode").asString()).isEqualTo("INSUFFICIENT_FUNDS");
        assertThat(balanceDetail.path("availableCentsAtDecision").asLong()).isEqualTo(5_000);
        assertThat(balanceDetail.path("amountCents").asLong()).isEqualTo(8_200);
        assertThat(balanceDetail.path("ruleVersion").asString()).isEqualTo("purchase-rules/1");
        assertThat(balanceDetail.path("ledgerEntryId").isNull()).isTrue();
        assertThat(balanceDetail.path("events").size()).isEqualTo(1);
        assertThat(balanceDetail.path("events").get(0).path("type").asString()).isEqualTo("DECIDED");

        JsonNode categoryDetail = body(t.attempt(owner, category.path("attemptId").asString()).andReturn());
        assertThat(categoryDetail.path("availableCentsAtDecision").isNull())
                .as("saldo só é exposto em INSUFFICIENT_FUNDS").isTrue();
    }

    @Test
    void replayOf201And202CreatesNoNewAttemptOrEvent() throws Exception {
        t.credit(meal, 50_000);
        t.purchase(mealShop, "k-201", meal, 1_500).andExpect(status().isCreated());
        t.purchase(mealShop, "k-202", meal, 20_000).andExpect(status().isAccepted());
        int attempts = t.attempts(meal);
        int events = t.events(meal);
        assertThat(attempts).isEqualTo(2);

        t.purchase(mealShop, "k-201", meal, 1_500).andExpect(status().isCreated());
        t.purchase(mealShop, "k-202", meal, 20_000).andExpect(status().isAccepted());
        t.purchase(mealShop, "k-201", meal, 1_500).andExpect(status().isCreated());

        assertThat(t.attempts(meal)).isEqualTo(attempts);
        assertThat(t.events(meal)).isEqualTo(events);
        assertThat(t.debits(meal)).isEqualTo(1);
    }

    @Test
    void resent422IsANewAttemptAndALaterApprovalNeverRewritesTheDecline() throws Exception {
        t.credit(meal, 50);
        t.purchase(mealShop, "k-retry", meal, 100).andExpect(status().isUnprocessableEntity());
        t.purchase(mealShop, "k-retry", meal, 100).andExpect(status().isUnprocessableEntity());
        assertThat(t.attempts(meal)).as("D1: cada avaliação 422 = nova tentativa").isEqualTo(2);

        t.credit(meal, 50);
        t.purchase(mealShop, "k-retry", meal, 100).andExpect(status().isCreated()); // semântica atual mantida
        List<String> states = jdbc.queryForList("SELECT estado FROM tentativa_compra WHERE carteira_id = ? "
                + "ORDER BY ocorrido_em, id", String.class, meal);
        assertThat(states).containsExactlyInAnyOrder("DECLINED", "DECLINED", "APPROVED");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM tentativa_evento e JOIN tentativa_compra t "
                + "ON t.id = e.tentativa_id WHERE t.carteira_id = ? AND e.sequencia > 1", Integer.class, meal)).isZero();
    }

    @Test
    void ownersAreIsolatedWithTheSame404AndWrongProfilesGet403() throws Exception {
        t.credit(meal, 10);
        t.purchase(mealShop, "k-iso", meal, 100).andExpect(status().isUnprocessableEntity());
        UUID mine = t.onlyAttempt(meal);
        UUID other = t.collaborator();
        t.purchase(mealShop, "k-other-wallet", t.wallet(other, "REFEICAO"), 1).andExpect(status().isUnprocessableEntity());

        MvcResult foreign = t.attempt(other, mine).andExpect(status().isNotFound()).andReturn();
        UUID random = UUID.randomUUID();
        MvcResult absent = t.attempt(other, random).andExpect(status().isNotFound()).andReturn();
        assertThat(withoutInstance(foreign)).isEqualTo(withoutInstance(absent));
        assertThat(foreign.getResponse().getContentAsString()).doesNotContain(owner.toString());
        t.attempt(other, "not-a-uuid").andExpect(status().isNotFound())
                .andExpect(jsonPath("$.detail").value("Tentativa não encontrada"));

        JsonNode otherPage = body(t.listAttempts(other, null).andReturn());
        assertThat(otherPage.path("items").size()).isEqualTo(1);
        assertThat(otherPage.path("items").get(0).path("attemptId").asString()).isNotEqualTo(mine.toString());

        for (UserProfile profile : new UserProfile[] {UserProfile.ESTABELECIMENTO, UserProfile.RH}) {
            UUID uid = profile == UserProfile.ESTABELECIMENTO ? mealShop : UUID.randomUUID();
            http.perform(get("/carteiras/me/tentativas").header("Authorization", t.bearer(profile, uid)))
                    .andExpect(status().isForbidden());
            http.perform(get("/carteiras/me/tentativas/" + mine).header("Authorization", t.bearer(profile, uid)))
                    .andExpect(status().isForbidden());
        }
        http.perform(get("/carteiras/me/tentativas")).andExpect(status().isUnauthorized());
        http.perform(get("/carteiras/me/tentativas/" + mine)).andExpect(status().isUnauthorized());
    }

    @Test
    void pendingWrongCodeInsufficientConfirmationThenApprovalShareOneAttemptAndNeverExposeTheCode() throws Exception {
        t.credit(meal, 30_000);
        UUID pendingId = pendingId(t.purchase(mealShop, "k-pend", meal, 20_000).andExpect(status().isAccepted()).andReturn());
        String code = code(pendingId);
        UUID attemptId = t.onlyAttempt(meal);

        JsonNode pending = body(t.attempt(owner, attemptId).andReturn());
        assertThat(pending.path("status").asString()).isEqualTo("PENDING_CONFIRMATION");
        assertThat(pending.path("reasonCode").isNull()).isTrue();
        assertThat(pending.path("pendingExpiresAt").isNull()).isFalse();

        t.confirm(mealShop, pendingId, wrong(code)).andExpect(status().isUnauthorized());
        t.purchase(mealShop, "k-spend", meal, 11_000).andExpect(status().isCreated());
        t.confirm(mealShop, pendingId, code).andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.detail").value("Saldo insuficiente para confirmar a compra"));

        MvcResult afterDecline = t.attempt(owner, attemptId).andReturn();
        JsonNode stillPending = body(afterDecline);
        assertThat(stillPending.path("status").asString())
                .as("decisão (a): a tentativa segue pendente").isEqualTo("PENDING_CONFIRMATION");
        assertThat(types(stillPending)).containsExactly("PENDING_CREATED", "CONFIRMATION_FAILED", "CONFIRMATION_DECLINED");
        JsonNode declined = stillPending.path("events").get(2);
        assertThat(declined.path("status").asString()).isEqualTo("DECLINED");
        assertThat(declined.path("reasonCode").asString()).isEqualTo("INSUFFICIENT_FUNDS");
        assertThat(stillPending.path("events").get(1).path("reasonCode").asString()).isEqualTo("CONFIRMATION_CODE_INVALID");

        t.credit(meal, 1_000);
        String confirmed = t.confirm(mealShop, pendingId, code).andExpect(status().isCreated()).andReturn()
                .getResponse().getContentAsString();
        long ledgerEntryId = json.readTree(confirmed).path("lancamentoId").asLong();

        MvcResult approvedResult = t.attempt(owner, attemptId).andReturn();
        JsonNode approved = body(approvedResult);
        assertThat(approved.path("status").asString()).isEqualTo("APPROVED");
        assertThat(approved.path("ledgerEntryId").asLong()).isEqualTo(ledgerEntryId);
        assertThat(types(approved)).containsExactly("PENDING_CREATED", "CONFIRMATION_FAILED", "CONFIRMATION_DECLINED", "CONFIRMED");
        assertThat(sequences(approved)).containsExactly(1, 2, 3, 4);
        assertThat(approved.path("version").asInt()).isEqualTo(4);
        String listed = t.listAttempts(owner, null).andReturn().getResponse().getContentAsString();
        for (String response : List.of(afterDecline.getResponse().getContentAsString(),
                approvedResult.getResponse().getContentAsString(), listed)) {
            assertThat(response).doesNotContain(code).doesNotContain("codigo").doesNotContain("k-pend");
        }
        assertThat(t.attempts(meal)).isEqualTo(2); // pendência + a compra k-spend
    }

    @Test
    void threeWrongCodesExhaustTheAttempt() throws Exception {
        t.credit(meal, 30_000);
        UUID pendingId = pendingId(t.purchase(mealShop, "k-exhaust", meal, 20_000).andReturn());
        String code = code(pendingId);
        for (int i = 0; i < 3; i++) t.confirm(mealShop, pendingId, wrong(code)).andExpect(status().isUnauthorized());
        t.confirm(mealShop, pendingId, code).andExpect(status().isLocked());

        JsonNode exhausted = body(t.attempt(owner, t.onlyAttempt(meal)).andReturn());
        assertThat(exhausted.path("status").asString()).isEqualTo("EXHAUSTED");
        assertThat(exhausted.path("reasonCode").asString()).isEqualTo("CONFIRMATION_ATTEMPTS_EXHAUSTED");
        assertThat(types(exhausted)).containsExactly("PENDING_CREATED", "CONFIRMATION_FAILED", "CONFIRMATION_FAILED",
                "CONFIRMATION_FAILED", "EXHAUSTED");
        assertThat(t.debits(meal)).isZero();
    }

    @Test
    void expiryIsProjectedByTheJavaClockWithoutWritingAndConfirmationsKeepTheirSideEffect() throws Exception {
        t.credit(meal, 30_000);
        UUID pendingId = pendingId(t.purchase(mealShop, "k-expire", meal, 20_000).andReturn());
        UUID attemptId = t.onlyAttempt(meal);
        clock.advance(Duration.ofMinutes(6));

        JsonNode projected = body(t.attempt(owner, attemptId).andReturn());
        assertThat(projected.path("status").asString()).isEqualTo("EXPIRED");
        assertThat(projected.path("reasonCode").asString()).isEqualTo("CONFIRMATION_EXPIRED");
        assertThat(projected.path("statusSource").asString()).isEqualTo("PROJECTED_EXPIRY");
        t.listAttempts(owner, null).andExpect(jsonPath("$.items[0].status").value("EXPIRED"));
        assertThat(pendingState(pendingId)).as("GET de tentativas não escreve").isEqualTo("PENDENTE");
        assertThat(t.events(meal)).isEqualTo(1);

        t.confirmations(owner).andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(0));
        assertThat(pendingState(pendingId)).as("/confirmacoes mantém o efeito de expirar").isEqualTo("EXPIRADA");
        JsonNode recorded = body(t.attempt(owner, attemptId).andReturn());
        assertThat(recorded.path("statusSource").asString()).isEqualTo("RECORDED");
        assertThat(types(recorded)).containsExactly("PENDING_CREATED", "EXPIRED");
    }

    @Test
    void confirmationsEndpointIsUnchanged() throws Exception {
        t.credit(meal, 30_000);
        UUID pendingId = pendingId(t.purchase(mealShop, "k-unchanged", meal, 20_000).andReturn());
        JsonNode list = body(t.confirmations(owner).andExpect(status().isOk()).andReturn());
        assertThat(list.size()).isEqualTo(1);
        Set<String> fields = new HashSet<>();
        list.get(0).propertyNames().forEach(fields::add);
        assertThat(fields).containsExactlyInAnyOrder("compraPendenteId", "estabelecimentoId", "categoria",
                "valorCentavos", "codigo", "expiraEm");
        assertThat(list.get(0).path("compraPendenteId").asString()).isEqualTo(pendingId.toString());
        assertThat(list.get(0).path("codigo").asString()).isEqualTo(code(pendingId));
        assertThat(list.get(0).path("categoria").asString()).isEqualTo("REFEICAO");
        assertThat(list.get(0).path("valorCentavos").asLong()).isEqualTo(20_000);
        for (UserProfile profile : new UserProfile[] {UserProfile.ESTABELECIMENTO, UserProfile.RH}) {
            http.perform(get("/carteiras/me/confirmacoes").header("Authorization", t.bearer(profile, UUID.randomUUID())))
                    .andExpect(status().isForbidden());
        }
    }

    @Test
    void reversalIsLinkedAndPreV9DebitsAreNotReconstructed() throws Exception {
        t.credit(meal, 10_000);
        long debit = json.readTree(t.purchase(mealShop, "k-rev", meal, 2_200).andExpect(status().isCreated()).andReturn()
                .getResponse().getContentAsString()).path("lancamentoId").asLong();
        long reversal = json.readTree(t.reverse(mealShop, debit).andExpect(status().isCreated()).andReturn()
                .getResponse().getContentAsString()).path("estornoId").asLong();

        JsonNode reversed = body(t.attempt(owner, t.onlyAttempt(meal)).andReturn());
        assertThat(reversed.path("status").asString()).isEqualTo("REVERSED");
        assertThat(reversed.path("ledgerEntryId").asLong()).isEqualTo(debit);
        assertThat(reversed.path("reversalLedgerEntryId").asLong()).isEqualTo(reversal);
        assertThat(types(reversed)).containsExactly("DECIDED", "REVERSED");

        Long legacy = jdbc.queryForObject("INSERT INTO lancamento (carteira_id, estabelecimento_id, tipo, valor_centavos) "
                + "VALUES (?, ?, 'DEBITO', 100) RETURNING id", Long.class, meal, mealShop);
        int before = jdbc.queryForObject("SELECT COUNT(*) FROM tentativa_compra", Integer.class);
        t.reverse(mealShop, legacy).andExpect(status().isCreated());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM tentativa_compra", Integer.class)).isEqualTo(before);
    }

    @Test
    void pendingQuotaIsADeclineWithTheSame409() throws Exception {
        t.credit(meal, 100_000);
        t.purchase(mealShop, "k-q1", meal, 20_000).andExpect(status().isAccepted());
        t.purchase(mealShop, "k-q2", meal, 20_000).andExpect(status().isAccepted());
        t.purchase(mealShop, "k-q3", meal, 20_000).andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value("Há confirmações pendentes demais para esta carteira"));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM tentativa_compra WHERE carteira_id = ? AND estado = 'DECLINED' "
                + "AND motivo = 'PENDING_LIMIT_REACHED'", Integer.class, meal)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM compra_pendente WHERE carteira_id = ?", Integer.class, meal))
                .isEqualTo(2);
    }

    @Test
    void technicalFailuresAreNeverRecorded() throws Exception {
        t.credit(meal, 10_000);
        t.purchase(mealShop, "k-tech", UUID.randomUUID(), 100).andExpect(status().isNotFound());
        t.purchase(mealShop, "k-ok", meal, 100).andExpect(status().isCreated());
        t.purchase(mealShop, "k-ok", meal, 200).andExpect(status().isConflict());
        t.purchase(mealShop, " ", meal, 100).andExpect(status().isBadRequest());
        t.purchase(UUID.randomUUID(), "k-no-shop", meal, 100).andExpect(status().isNotFound());
        assertThat(t.attempts(meal)).isEqualTo(1);
    }

    @Test
    void twentyConcurrentPurchasesProduceEvidenceConsistentWithTheLedger() throws Exception {
        t.credit(meal, 5 * 1_000);
        ExecutorService pool = Executors.newFixedThreadPool(20);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<Integer>> results = new ArrayList<>();
            for (int i = 0; i < 20; i++) {
                String key = "k-conc-" + i;
                results.add(pool.submit(() -> {
                    start.await();
                    return t.purchase(mealShop, key, meal, 1_000).andReturn().getResponse().getStatus();
                }));
            }
            start.countDown();
            List<Integer> statuses = new ArrayList<>();
            for (Future<Integer> result : results) statuses.add(result.get(30, TimeUnit.SECONDS));
            assertThat(statuses).filteredOn(s -> s == 201).hasSize(5);
            assertThat(statuses).filteredOn(s -> s == 422).hasSize(15);
        } finally {
            pool.shutdownNow();
        }
        assertThat(t.balance(meal)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM tentativa_compra WHERE carteira_id = ? AND estado = 'APPROVED'",
                Integer.class, meal)).isEqualTo(5);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM tentativa_compra WHERE carteira_id = ? AND estado = 'DECLINED' "
                + "AND motivo = 'INSUFFICIENT_FUNDS'", Integer.class, meal)).isEqualTo(15);
        assertThat(jdbc.queryForList("SELECT lancamento_id FROM tentativa_compra WHERE carteira_id = ? AND estado = 'APPROVED' "
                + "ORDER BY lancamento_id", Long.class, meal))
                .isEqualTo(jdbc.queryForList("SELECT id FROM lancamento WHERE carteira_id = ? AND tipo = 'DEBITO' ORDER BY id",
                        Long.class, meal));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM tentativa_compra t WHERE carteira_id = ? AND estado = 'DECLINED' "
                + "AND (SELECT saldo_disponivel_centavos FROM tentativa_evento e WHERE e.tentativa_id = t.id) <> 0",
                Integer.class, meal)).as("recusas veem o saldo sob FOR UPDATE: sempre 0 depois dos 5 débitos").isZero();
        assertThat(t.events(meal)).isEqualTo(20);
    }

    @Test
    void tenConcurrentCorrectConfirmationsRecordExactlyOneConfirmedEvent() throws Exception {
        t.credit(meal, 30_000);
        UUID pendingId = pendingId(t.purchase(mealShop, "k-conc-otp", meal, 20_000).andReturn());
        String code = code(pendingId);
        ExecutorService pool = Executors.newFixedThreadPool(10);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<Integer>> results = new ArrayList<>();
            for (int i = 0; i < 10; i++) {
                results.add(pool.submit(() -> {
                    start.await();
                    return t.confirm(mealShop, pendingId, code).andReturn().getResponse().getStatus();
                }));
            }
            start.countDown();
            List<Integer> statuses = new ArrayList<>();
            for (Future<Integer> result : results) statuses.add(result.get(30, TimeUnit.SECONDS));
            assertThat(statuses).filteredOn(s -> s == 201).hasSize(1);
        } finally {
            pool.shutdownNow();
        }
        JsonNode attempt = body(t.attempt(owner, t.onlyAttempt(meal)).andReturn());
        assertThat(types(attempt)).containsExactly("PENDING_CREATED", "CONFIRMED");
        assertThat(t.debits(meal)).isEqualTo(1);
    }

    @Test
    void failingToRecordADeclineKeepsThe422AndInventsNothing() throws Exception {
        t.credit(meal, 10);
        failInserts("tentativa_compra", "NEW.valor_centavos = 4242");
        try {
            long before = metrics.evidenceUnavailableCount();
            t.purchase(mealShop, "k-fail-decline", meal, 4_242).andExpect(status().isUnprocessableEntity())
                    .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                    .andExpect(jsonPath("$.detail").value(REJECTED));
            assertThat(metrics.evidenceUnavailableCount()).isEqualTo(before + 1);
            assertThat(t.attempts(meal)).isZero();
            assertThat(t.debits(meal)).isZero();
            t.listAttempts(owner, null).andExpect(jsonPath("$.items.length()").value(0));
        } finally {
            dropFailure("tentativa_compra");
        }
    }

    @Test
    void failingToRecordAnApprovalRollsBackTheDebitAndKeepsTheKeyUsable() throws Exception {
        t.credit(meal, 10_000);
        failInserts("tentativa_compra", "NEW.valor_centavos = 4242");
        try {
            assertThatThrownBy(() -> t.purchase(mealShop, "k-fail-approve", meal, 4_242))
                    .hasRootCauseInstanceOf(org.postgresql.util.PSQLException.class);
            assertThat(t.debits(meal)).isZero();
            assertThat(t.attempts(meal)).isZero();
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM compra_idempotencia WHERE idempotency_key = 'k-fail-approve'",
                    Integer.class)).isZero();
        } finally {
            dropFailure("tentativa_compra");
        }
        t.purchase(mealShop, "k-fail-approve", meal, 4_242).andExpect(status().isCreated());
        assertThat(t.debits(meal)).isEqualTo(1);
        assertThat(t.attempts(meal)).isEqualTo(1);
    }

    @Test
    void failingToRecordAWrongCodeEventStillCountsTheAttempt() throws Exception {
        t.credit(meal, 30_000);
        UUID pendingId = pendingId(t.purchase(mealShop, "k-fail-otp", meal, 20_000).andReturn());
        failInserts("tentativa_evento", "NEW.tipo = 'CONFIRMATION_FAILED'");
        try {
            long before = metrics.evidenceUnavailableCount();
            t.confirm(mealShop, pendingId, wrong(code(pendingId))).andExpect(status().isUnauthorized());
            assertThat(jdbc.queryForObject("SELECT tentativas FROM compra_pendente WHERE id = ?", Integer.class, pendingId))
                    .isEqualTo(1);
            assertThat(metrics.evidenceUnavailableCount()).isEqualTo(before + 1);
            assertThat(t.events(meal)).isEqualTo(1);
        } finally {
            dropFailure("tentativa_evento");
        }
    }

    @Test
    void paginationWindowAndCursorAreValidated() throws Exception {
        t.credit(meal, 10);
        for (int i = 0; i < 3; i++) {
            t.purchase(mealShop, "k-page-" + i, meal, 100).andExpect(status().isUnprocessableEntity());
            clock.advance(Duration.ofSeconds(1));
        }
        JsonNode first = body(t.listAttempts(owner, "limit=2").andExpect(status().isOk()).andReturn());
        assertThat(first.path("items").size()).isEqualTo(2);
        String cursor = first.path("nextCursor").asString();
        assertThat(cursor).isNotBlank();
        JsonNode second = body(t.listAttempts(owner, "limit=2&cursor=" + cursor).andReturn());
        assertThat(second.path("items").size()).isEqualTo(1);
        assertThat(second.path("nextCursor").isNull()).isTrue();
        Set<String> ids = new HashSet<>();
        for (JsonNode page : List.of(first, second)) page.path("items").forEach(item -> ids.add(item.path("attemptId").asString()));
        assertThat(ids).hasSize(3);

        Instant now = clock.instant();
        t.listAttempts(owner, "from=" + now.minus(Duration.ofDays(31)) + "&to=" + now).andExpect(status().isBadRequest());
        t.listAttempts(owner, "from=" + now + "&to=" + now).andExpect(status().isBadRequest());
        t.listAttempts(owner, "limit=51").andExpect(status().isBadRequest());
        t.listAttempts(owner, "limit=0").andExpect(status().isBadRequest());
        t.listAttempts(owner, "cursor=not-a-cursor").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value("Parâmetros de consulta inválidos"));
        t.listAttempts(owner, "from=yesterday").andExpect(status().isBadRequest());
        t.listAttempts(owner, "from=" + now.minus(Duration.ofHours(1)) + "&to=" + now.minus(Duration.ofMinutes(59)))
                .andExpect(jsonPath("$.items.length()").value(0));
    }

    @Test
    void eventsAreAppendOnly() throws Exception {
        t.credit(meal, 10);
        t.purchase(mealShop, "k-append", meal, 100).andExpect(status().isUnprocessableEntity());
        assertThatThrownBy(() -> jdbc.update("UPDATE tentativa_evento SET motivo = NULL")).isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> jdbc.update("DELETE FROM tentativa_evento")).isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> jdbc.execute("TRUNCATE tentativa_evento CASCADE")).isInstanceOf(DataAccessException.class);
    }

    @Test
    void readsReturn503WhenEvidenceIsLockedAndNeverPretendItIsADecline() throws Exception {
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        Future<?> holder = pool.submit(() -> new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            jdbc.execute("LOCK TABLE tentativa_compra IN ACCESS EXCLUSIVE MODE");
            locked.countDown();
            awaitQuietly(release);
        }));
        try {
            assertThat(locked.await(5, TimeUnit.SECONDS)).isTrue();
            t.listAttempts(owner, null).andExpect(status().isServiceUnavailable())
                    .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                    .andExpect(jsonPath("$.detail").value("Evidência temporariamente indisponível; tente novamente."));
        } finally {
            release.countDown();
            holder.get(10, TimeUnit.SECONDS);
            pool.shutdownNow();
        }
    }

    private void failInserts(String table, String condition) {
        jdbc.execute("CREATE OR REPLACE FUNCTION test_fail_" + table + "() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN "
                + "IF " + condition + " THEN RAISE EXCEPTION 'falha injetada pelo teste'; END IF; RETURN NEW; END; $$");
        jdbc.execute("CREATE TRIGGER test_fail_" + table + " BEFORE INSERT ON " + table
                + " FOR EACH ROW EXECUTE FUNCTION test_fail_" + table + "()");
    }

    private void dropFailure(String table) {
        jdbc.execute("DROP TRIGGER IF EXISTS test_fail_" + table + " ON " + table);
        jdbc.execute("DROP FUNCTION IF EXISTS test_fail_" + table + "()");
    }

    private String pendingState(UUID pendingId) {
        return jdbc.queryForObject("SELECT estado FROM compra_pendente WHERE id = ?", String.class, pendingId);
    }

    private UUID pendingId(MvcResult result) throws Exception {
        return UUID.fromString(json.readTree(result.getResponse().getContentAsString()).path("compraPendenteId").asString());
    }

    private String code(UUID pendingId) {
        var row = jdbc.queryForMap("SELECT carteira_id, criado_em FROM compra_pendente WHERE id = ?", pendingId);
        Instant createdAt = ((OffsetDateTime) jdbc.queryForObject("SELECT criado_em FROM compra_pendente WHERE id = ?",
                OffsetDateTime.class, pendingId)).toInstant();
        return otp.derive(pendingId, (UUID) row.get("carteira_id"), createdAt);
    }

    private static String wrong(String code) {
        return code.equals("000000") ? "111111" : "000000";
    }

    private JsonNode body(MvcResult result) throws Exception {
        return json.readTree(result.getResponse().getContentAsString());
    }

    private String withoutInstance(MvcResult result) throws Exception {
        JsonNode node = body(result);
        return node.path("status").asInt() + "|" + node.path("title").asString() + "|" + node.path("detail").asString()
                + "|" + result.getResponse().getContentType();
    }

    private static List<String> types(JsonNode detail) {
        List<String> types = new ArrayList<>();
        detail.path("events").forEach(event -> types.add(event.path("type").asString()));
        return types;
    }

    private static List<Integer> sequences(JsonNode detail) {
        List<Integer> sequences = new ArrayList<>();
        detail.path("events").forEach(event -> sequences.add(event.path("sequence").asInt()));
        return sequences;
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
        }
    }

    @SuppressWarnings("unused")
    private static <T> T call(Callable<T> callable) throws Exception { return callable.call(); }
}
