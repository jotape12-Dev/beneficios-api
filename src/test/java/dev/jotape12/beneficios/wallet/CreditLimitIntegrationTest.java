package dev.jotape12.beneficios.wallet;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import dev.jotape12.beneficios.user.UserProfile;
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
class CreditLimitIntegrationTest {
    private static final UUID HR = UUID.fromString("00000000-0000-0000-0000-000000000001");
    private static final UUID ESTABLISHMENT = UUID.fromString("00000000-0000-0000-0000-000000000003");
    private static final String CREDIT_DETAIL = "Cada crédito pode ser de no máximo R$ 10.000,00";
    private static final String BALANCE_DETAIL = "O crédito deixaria o saldo da carteira acima do máximo de R$ 100.000,00";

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
    void creditOfExactlyTheMaximumPassesAndOneMoreCentIsRefusedWithoutEntry() throws Exception {
        credit(1_000_000).andExpect(status().isCreated());

        for (long amount : new long[] {1_000_001, Long.MAX_VALUE}) {
            expectRefusal(credit(amount), CREDIT_DETAIL);
        }

        assertThat(entries("CREDITO")).isEqualTo(1);
        expectBalance(1_000_000);
    }

    @Test
    void creditsFillTheWalletExactlyToTheMaximumBalanceAndResumeAfterAPurchase() throws Exception {
        for (int i = 0; i < 10; i++) credit(1_000_000).andExpect(status().isCreated());

        expectRefusal(credit(1), BALANCE_DETAIL);
        assertThat(entries("CREDITO")).isEqualTo(10);
        expectBalance(10_000_000);

        purchase(400);
        expectRefusal(credit(401), BALANCE_DETAIL);
        credit(400).andExpect(status().isCreated());
        expectBalance(10_000_000);
    }

    @Test
    void concurrentCreditsNeverPassTheMaximumBalance() throws Exception {
        existingCredit(10_000_000 - 350);
        List<Callable<Integer>> requests = new ArrayList<>();
        for (int i = 0; i < 10; i++) requests.add(() -> code(credit(100)));

        List<Integer> codes = together(requests);

        assertThat(codes).filteredOn(code -> code == 201).hasSize(3);
        assertThat(codes).filteredOn(code -> code == 422).hasSize(7);
        assertThat(entries("CREDITO")).isEqualTo(4);
        expectBalance(10_000_000 - 50);
    }

    @Test
    void reversalIsNotLimitedByTheMaximumBalance() throws Exception {
        credit(1_000).andExpect(status().isCreated());
        long purchaseId = purchase(400);
        existingCredit(10_000_000 - 1_000);
        credit(400).andExpect(status().isCreated());

        reverse(purchaseId).andExpect(status().isCreated());

        expectBalance(10_000_400);
        expectRefusal(credit(1), BALANCE_DETAIL);
    }

    @Test
    void walletAlreadyAboveTheMaximumRefusesCreditsButKeepsPurchasesAndReversals() throws Exception {
        existingCredit(25_000_000);

        expectRefusal(credit(1), BALANCE_DETAIL);
        long purchaseId = purchase(400);
        expectBalance(24_999_600);
        reverse(purchaseId).andExpect(status().isCreated());
        expectBalance(25_000_000);
        assertThat(entries("CREDITO")).isEqualTo(1);
    }

    /** Saldo que já existia: grava direto, sem passar pelos limites do crédito. */
    private void existingCredit(long amount) {
        jdbc.update("INSERT INTO lancamento (carteira_id, tipo, valor_centavos) VALUES (?, 'CREDITO', ?)", wallet, amount);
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

    private void expectRefusal(ResultActions response, String detail) throws Exception {
        response.andExpect(status().isUnprocessableEntity())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.status").value(422))
                .andExpect(jsonPath("$.detail").value(detail));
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

    private String bearer(UserProfile profile, UUID uid) {
        Instant now = Instant.now();
        JwtClaimsSet claims = JwtClaimsSet.builder().issuer("beneficios-api").subject("integration-test@example.invalid")
                .issuedAt(now).expiresAt(now.plusSeconds(600)).claim("perfil", profile.name()).claim("uid", uid.toString()).build();
        return "Bearer " + jwtEncoder.encode(JwtEncoderParameters.from(
                JwsHeader.with(MacAlgorithm.HS256).build(), claims)).getTokenValue();
    }
}
