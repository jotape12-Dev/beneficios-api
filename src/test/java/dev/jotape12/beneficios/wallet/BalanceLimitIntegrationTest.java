package dev.jotape12.beneficios.wallet;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import dev.jotape12.beneficios.user.UserProfile;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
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
import org.springframework.test.web.servlet.ResultActions;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("local")
class BalanceLimitIntegrationTest {
    private static final UUID HR = UUID.fromString("00000000-0000-0000-0000-000000000001");
    private static final UUID ESTABLISHMENT = UUID.fromString("00000000-0000-0000-0000-000000000003");
    private static final String LIMIT_DETAIL = "O saldo da carteira ultrapassaria o valor máximo suportado";

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("DB_URL", POSTGRES::getJdbcUrl);
        registry.add("DB_USERNAME", POSTGRES::getUsername);
        registry.add("DB_PASSWORD", POSTGRES::getPassword);
        registry.add("JWT_SECRET", () -> "test-only-secret-with-at-least-48-bytes-long-for-hmac");
        registry.add("COMPRA_OTP_KEY", () -> "test-only-otp-secret-different-and-at-least-32-bytes");
        registry.add("spring.datasource.hikari.maximum-pool-size", () -> "30");
        // Tetos comerciais fora do caminho: aqui só vale a proteção do tipo numérico.
        registry.add("app.credito.limite-centavos", () -> Long.MAX_VALUE);
        registry.add("app.credito.saldo-limite-centavos", () -> Long.MAX_VALUE);
    }

    @Autowired MockMvc http;
    @Autowired JwtEncoder jwtEncoder;
    @Autowired JdbcTemplate jdbc;

    private UUID collaborator;
    private UUID wallet;

    @BeforeEach
    void createWalletWithItsOwnCollaborator() {
        collaborator = UUID.randomUUID();
        wallet = UUID.randomUUID();
        jdbc.update("INSERT INTO app_user (id, username, password_hash, profile, enabled) "
                + "VALUES (?, ?, 'x', 'COLABORADOR', TRUE)", collaborator, collaborator + "@example.invalid");
        jdbc.update("INSERT INTO carteira (id, colaborador_id, categoria) VALUES (?, ?, 'REFEICAO')", wallet, collaborator);
    }

    @Test
    void creditFillsTheWalletExactlyToTheLimitAndOneMoreCentIsRefusedWithoutEntry() throws Exception {
        credit(Long.MAX_VALUE - 1).andExpect(status().isCreated());
        credit(1).andExpect(status().isCreated());

        for (long amount : new long[] {1, Long.MAX_VALUE}) {
            expectLimit(credit(amount));
        }

        assertThat(entries("CREDITO")).isEqualTo(2);
        expectBalance(Long.MAX_VALUE);
    }

    @Test
    void reversalThatWouldPassTheLimitIsRefusedAndWorksOnceThereIsRoom() throws Exception {
        credit(1_000).andExpect(status().isCreated());
        long purchaseId = purchase(400);
        credit(Long.MAX_VALUE - 600).andExpect(status().isCreated());

        expectLimit(reverse(purchaseId));
        assertThat(entries("ESTORNO")).isZero();
        expectBalance(Long.MAX_VALUE);

        purchase(400);
        reverse(purchaseId).andExpect(status().isCreated());
        expectBalance(Long.MAX_VALUE);
        // Carteira cheia de novo: o estorno repetido continua sendo 409, não o erro de limite.
        reverse(purchaseId).andExpect(status().isConflict()).andExpect(jsonPath("$.detail").value("Compra já estornada"));
        assertThat(entries("ESTORNO")).isEqualTo(1);
    }

    @Test
    void concurrentCreditsNeverPassTheLimit() throws Exception {
        credit(Long.MAX_VALUE - 350).andExpect(status().isCreated());
        List<Callable<Integer>> requests = new ArrayList<>();
        for (int i = 0; i < 10; i++) requests.add(() -> code(credit(100)));

        List<Integer> codes = together(requests);

        assertThat(codes).filteredOn(code -> code == 201).hasSize(3);
        assertThat(codes).filteredOn(code -> code == 422).hasSize(7);
        assertThat(entries("CREDITO")).isEqualTo(4);
        expectBalance(Long.MAX_VALUE - 50);
    }

    @Test
    void concurrentCreditAndReversalShareTheSameRoom() throws Exception {
        credit(1_000).andExpect(status().isCreated());
        long purchaseId = purchase(400);
        credit(Long.MAX_VALUE - 1_000).andExpect(status().isCreated());

        List<Integer> codes = together(List.of(() -> code(credit(400)), () -> code(reverse(purchaseId))));

        assertThat(codes).containsExactlyInAnyOrder(201, 422);
        expectBalance(Long.MAX_VALUE);
    }

    /** Retrato do estado herdado: a correção impede novos casos, mas não recupera a carteira que já passou. */
    @Test
    void walletAlreadyPastTheLimitRefusesNewMoneyAndStaysUnreadable() throws Exception {
        credit(1_000).andExpect(status().isCreated());
        long purchaseId = purchase(400);
        for (long amount : new long[] {Long.MAX_VALUE, 1}) {
            jdbc.update("INSERT INTO lancamento (carteira_id, tipo, valor_centavos) VALUES (?, 'CREDITO', ?)", wallet, amount);
        }
        BigDecimal before = rawBalance();

        expectLimit(credit(1));
        expectLimit(reverse(purchaseId));

        assertThat(rawBalance()).isEqualByComparingTo(before);
        assertThatThrownBy(this::readBalance).hasRootCauseInstanceOf(ArithmeticException.class);
        assertThatThrownBy(() -> purchase(1)).hasRootCauseInstanceOf(ArithmeticException.class);
        http.perform(get("/carteiras/me/extrato").header("Authorization", bearer(UserProfile.COLABORADOR, collaborator)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.content", hasSize(4)));
    }

    private ResultActions credit(long amount) throws Exception {
        return http.perform(post("/carteiras/{id}/creditos", wallet).header("Authorization", bearer(UserProfile.RH, HR))
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .contentType(MediaType.APPLICATION_JSON).content("{\"valorCentavos\":" + amount + "}"));
    }

    private long purchase(long amount) throws Exception {
        String body = http.perform(post("/compras").header("Authorization", bearer(UserProfile.ESTABELECIMENTO, ESTABLISHMENT))
                        .header("Idempotency-Key", UUID.randomUUID().toString()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"carteiraId\":\"" + wallet + "\",\"valorCentavos\":" + amount + "}"))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        Number id = com.jayway.jsonpath.JsonPath.read(body, "$.lancamentoId");
        return id.longValue();
    }

    private ResultActions reverse(long purchaseId) throws Exception {
        return http.perform(post("/compras/{id}/estorno", purchaseId)
                .header("Authorization", bearer(UserProfile.ESTABELECIMENTO, ESTABLISHMENT)));
    }

    private ResultActions readBalance() throws Exception {
        return http.perform(get("/carteiras/me/saldo").header("Authorization", bearer(UserProfile.COLABORADOR, collaborator)));
    }

    private void expectBalance(long expected) throws Exception {
        String body = readBalance().andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        Number balance = com.jayway.jsonpath.JsonPath.read(body, "$[0].saldoCentavos");
        assertThat(balance.longValue()).isEqualTo(expected);
    }

    private void expectLimit(ResultActions response) throws Exception {
        response.andExpect(status().isUnprocessableEntity())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.status").value(422))
                .andExpect(jsonPath("$.detail").value(LIMIT_DETAIL));
    }

    private int code(ResultActions response) {
        return response.andReturn().getResponse().getStatus();
    }

    private List<Integer> together(List<Callable<Integer>> requests) throws Exception {
        CountDownLatch ready = new CountDownLatch(requests.size());
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(requests.size());
        try {
            List<Future<Integer>> futures = new ArrayList<>();
            for (Callable<Integer> request : requests) {
                futures.add(executor.submit(() -> {
                    ready.countDown();
                    start.await(10, TimeUnit.SECONDS);
                    return request.call();
                }));
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            List<Integer> codes = new ArrayList<>();
            for (Future<Integer> future : futures) codes.add(future.get(20, TimeUnit.SECONDS));
            return codes;
        } finally {
            start.countDown();
            executor.shutdownNow();
        }
    }

    private int entries(String type) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM lancamento WHERE carteira_id = ? AND tipo = ?",
                Integer.class, wallet, type);
    }

    private BigDecimal rawBalance() {
        return jdbc.queryForObject("SELECT SUM(CASE WHEN tipo = 'DEBITO' THEN -valor_centavos ELSE valor_centavos END) "
                + "FROM lancamento WHERE carteira_id = ?", BigDecimal.class, wallet);
    }

    private String bearer(UserProfile profile, UUID uid) {
        Instant now = Instant.now();
        JwtClaimsSet claims = JwtClaimsSet.builder().issuer("beneficios-api").subject("integration-test@example.invalid")
                .issuedAt(now).expiresAt(now.plusSeconds(600)).claim("perfil", profile.name()).claim("uid", uid.toString()).build();
        return "Bearer " + jwtEncoder.encode(JwtEncoderParameters.from(
                JwsHeader.with(MacAlgorithm.HS256).build(), claims)).getTokenValue();
    }
}
