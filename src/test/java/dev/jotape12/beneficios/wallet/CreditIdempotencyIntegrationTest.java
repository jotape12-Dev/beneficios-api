package dev.jotape12.beneficios.wallet;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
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
import org.springframework.dao.DataAccessException;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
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
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Testcontainers
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("local")
class CreditIdempotencyIntegrationTest {
    private static final UUID HR = UUID.fromString("00000000-0000-0000-0000-000000000001");
    private static final UUID ESTABLISHMENT = UUID.fromString("00000000-0000-0000-0000-000000000003");
    private static final String KEY_DETAIL = "Idempotency-Key deve conter de 1 a 128 caracteres não brancos";
    private static final String CONFLICT_DETAIL = "Idempotency-Key já foi usada com outra requisição";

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
    @Autowired JsonMapper json;
    @Autowired PlatformTransactionManager transactionManager;

    private UUID collaborator;
    private UUID wallet;
    private String key;

    @BeforeEach
    void createWalletWithItsOwnCollaborator() {
        collaborator = createUser(UserProfile.COLABORADOR);
        wallet = createWallet(UUID.randomUUID());
        key = UUID.randomUUID().toString();
    }

    /** O defeito: a resposta se perde e o RH toca de novo. */
    @Test
    void repeatedCreditReturnsTheOriginalResponseWithoutANewEntry() throws Exception {
        String original = body(credit(key, wallet, 5_000).andExpect(status().isCreated())
                .andExpect(jsonPath("$.carteiraId").value(wallet.toString()))
                .andExpect(jsonPath("$.valorCentavos").value(5_000)));

        ResultActions replay = http.perform(request(HR, wallet).header("Idempotency-Key", key)
                .content("{ \"valorCentavos\" :  5000 }"));

        replay.andExpect(status().isCreated()).andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON));
        assertThat(entries(wallet)).isEqualTo(1);
        assertThat(body(replay)).isEqualTo(original);
        assertThat(balance()).isEqualTo(5_000);
    }

    @Test
    void replayIsNotReevaluatedAfterTheWalletBecomesFullOrIsSpent() throws Exception {
        String original = body(credit(key, wallet, 1_000_000).andExpect(status().isCreated()));
        for (int i = 0; i < 9; i++) credit(newKey(), wallet, 1_000_000).andExpect(status().isCreated());
        credit(newKey(), wallet, 1).andExpect(status().isUnprocessableEntity());

        assertThat(body(credit(key, wallet, 1_000_000).andExpect(status().isCreated()))).isEqualTo(original);
        purchase(400);
        assertThat(body(credit(key, wallet, 1_000_000).andExpect(status().isCreated()))).isEqualTo(original);

        assertThat(entries(wallet)).isEqualTo(10);
        assertThat(balance()).isEqualTo(10_000_000 - 400);
    }

    @Test
    void sameKeyWithAnotherAmountOrWalletConflictsWithoutEntry() throws Exception {
        UUID other = createWallet(UUID.randomUUID());
        credit(key, wallet, 5_000).andExpect(status().isCreated());

        expectProblem(credit(key, wallet, 5_001), 409, CONFLICT_DETAIL);
        expectProblem(credit(key, other, 5_000), 409, CONFLICT_DETAIL);
        expectProblem(credit(key, UUID.randomUUID(), 5_000), 409, CONFLICT_DETAIL);

        assertThat(entries(wallet)).isEqualTo(1);
        assertThat(entries(other)).isZero();
    }

    @Test
    void missingBlankOrLongKeyIsRefusedWithoutEntry() throws Exception {
        expectProblem(http.perform(request(HR, wallet).content("{\"valorCentavos\":100}")), 400, KEY_DETAIL);
        for (String invalid : List.of("", "   ", "k".repeat(129))) {
            expectProblem(credit(invalid, wallet, 100), 400, KEY_DETAIL);
        }
        assertThat(entries(wallet)).isZero();

        String longest = (key + "k".repeat(128)).substring(0, 128);
        credit(longest, wallet, 100).andExpect(status().isCreated());
        credit(longest, wallet, 100).andExpect(status().isCreated());
        assertThat(entries(wallet)).isEqualTo(1);
    }

    @Test
    void newKeyOrAnotherRhUserIsANewCredit() throws Exception {
        UUID otherHr = createUser(UserProfile.RH);
        credit(key, wallet, 100).andExpect(status().isCreated());
        credit(newKey(), wallet, 100).andExpect(status().isCreated());
        credit(otherHr, key, wallet, 100).andExpect(status().isCreated());

        assertThat(entries(wallet)).isEqualTo(3);
    }

    @Test
    void refusalDoesNotConsumeTheKey() throws Exception {
        UUID later = UUID.randomUUID();
        credit(key, later, 100).andExpect(status().isNotFound());
        createWallet(later);
        credit(key, later, 100).andExpect(status().isCreated());

        String balanceKey = newKey();
        existingCredit(10_000_000);
        credit(balanceKey, wallet, 400).andExpect(status().isUnprocessableEntity());
        purchase(400);
        credit(balanceKey, wallet, 400).andExpect(status().isCreated());
        credit(balanceKey, wallet, 400).andExpect(status().isCreated());
        assertThat(entries(wallet)).isEqualTo(2);
    }

    @Test
    void concurrentRepetitionsCreateOneEntryAndReturnTheSameResponse() throws Exception {
        List<Callable<MockHttpServletResponse>> requests = new ArrayList<>();
        for (int i = 0; i < 10; i++) requests.add(() -> response(credit(key, wallet, 700)));

        List<MockHttpServletResponse> responses = together(requests);

        assertThat(responses).extracting(MockHttpServletResponse::getStatus).containsOnly(201);
        assertThat(entries(wallet)).isEqualTo(1);
        List<String> bodies = new ArrayList<>();
        for (MockHttpServletResponse response : responses) bodies.add(response.getContentAsString());
        assertThat(bodies.stream().distinct()).hasSize(1);
    }

    @Test
    void concurrentRequestsWithTheSameKeyAndDifferentContentAcceptOnlyOne() throws Exception {
        UUID other = createWallet(UUID.randomUUID());
        List<Callable<MockHttpServletResponse>> requests = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            long amount = 100 + i;
            requests.add(() -> response(credit(key, wallet, amount)));
            requests.add(() -> response(credit(key, other, amount)));
        }

        List<Integer> codes = together(requests).stream().map(MockHttpServletResponse::getStatus).toList();

        assertThat(codes).filteredOn(code -> code == 201).hasSize(1);
        assertThat(codes).filteredOn(code -> code == 409).hasSize(7);
        assertThat(entries(wallet) + entries(other)).isEqualTo(1);
    }

    @Test
    void busyWalletAnswers503AndTheSameKeyCreditsOnceLater() throws Exception {
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<?> holder = executor.submit(() -> new TransactionTemplate(transactionManager).executeWithoutResult(s -> {
                jdbc.queryForList("SELECT id FROM carteira WHERE id = ? FOR UPDATE", wallet);
                locked.countDown();
                try {
                    release.await(30, TimeUnit.SECONDS);
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                }
            }));
            assertThat(locked.await(10, TimeUnit.SECONDS)).isTrue();
            credit(key, wallet, 100).andExpect(status().isServiceUnavailable());
            release.countDown();
            holder.get(10, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            executor.shutdownNow();
        }
        assertThat(entries(wallet)).isZero();

        credit(key, wallet, 100).andExpect(status().isCreated());
        credit(key, wallet, 100).andExpect(status().isCreated());
        assertThat(entries(wallet)).isEqualTo(1);
    }

    /** A chave só pode ser gravada junto do lançamento: sem uma, o outro também não fica. */
    @Test
    void entryIsRolledBackWhenTheKeyCannotBeStored() {
        assertThatThrownBy(() -> credit(UUID.randomUUID(), key, wallet, 100))
                .hasRootCauseInstanceOf(org.postgresql.util.PSQLException.class);
        assertThat(entries(wallet)).isZero();
    }

    @Test
    void storedKeysAreAppendOnly() throws Exception {
        credit(key, wallet, 100).andExpect(status().isCreated());

        for (String change : List.of("UPDATE credito_idempotencia SET response_body = '{}'",
                "DELETE FROM credito_idempotencia", "TRUNCATE TABLE credito_idempotencia")) {
            assertThatThrownBy(() -> jdbc.execute(change)).isInstanceOf(DataAccessException.class)
                    .hasMessageContaining("append-only");
        }
    }

    @Test
    void openApiDeclaresTheRequiredKeyAndTheResponses() throws Exception {
        JsonNode operation = json.readTree(body(http.perform(get("/v3/api-docs")).andExpect(status().isOk())))
                .path("paths").path("/carteiras/{id}/creditos").path("post");

        JsonNode header = null;
        for (JsonNode parameter : operation.path("parameters")) {
            if ("Idempotency-Key".equals(parameter.path("name").asString(""))) header = parameter;
        }
        assertThat(header).isNotNull();
        assertThat(header.path("in").asString("")).isEqualTo("header");
        assertThat(header.path("required").asBoolean(false)).isTrue();
        assertThat(header.path("schema").path("minLength").asInt()).isEqualTo(1);
        assertThat(header.path("schema").path("maxLength").asInt()).isEqualTo(128);
        assertThat(operation.path("responses").path("201").path("content").path("application/json")
                .path("schema").path("$ref").asString("")).isEqualTo("#/components/schemas/CreditReceipt");
        for (String code : List.of("400", "401", "403", "404", "409", "422", "503")) {
            assertThat(operation.path("responses").path(code).path("content").path("application/problem+json")
                    .path("schema").path("$ref").asString("")).as(code).isEqualTo("#/components/schemas/ProblemDetail");
        }
    }

    private ResultActions credit(String idempotencyKey, UUID walletId, long amount) throws Exception {
        return credit(HR, idempotencyKey, walletId, amount);
    }

    private ResultActions credit(UUID hr, String idempotencyKey, UUID walletId, long amount) throws Exception {
        return http.perform(request(hr, walletId).header("Idempotency-Key", idempotencyKey)
                .content("{\"valorCentavos\":" + amount + "}"));
    }

    private MockHttpServletRequestBuilder request(UUID hr, UUID walletId) {
        return post("/carteiras/{id}/creditos", walletId).header("Authorization", bearer(UserProfile.RH, hr))
                .contentType(MediaType.APPLICATION_JSON);
    }

    private void purchase(long amount) throws Exception {
        http.perform(post("/compras").header("Authorization", bearer(UserProfile.ESTABELECIMENTO, ESTABLISHMENT))
                        .header("Idempotency-Key", newKey()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"carteiraId\":\"" + wallet + "\",\"valorCentavos\":" + amount + "}"))
                .andExpect(status().isCreated());
    }

    private void expectProblem(ResultActions response, int code, String detail) throws Exception {
        response.andExpect(status().is(code))
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.status").value(code)).andExpect(jsonPath("$.detail").value(detail));
    }

    private long balance() throws Exception {
        Number balance = com.jayway.jsonpath.JsonPath.read(body(http.perform(get("/carteiras/me/saldo")
                .header("Authorization", bearer(UserProfile.COLABORADOR, collaborator)))
                .andExpect(status().isOk())), "$[0].saldoCentavos");
        return balance.longValue();
    }

    private int entries(UUID walletId) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM lancamento WHERE carteira_id = ? AND tipo = 'CREDITO'",
                Integer.class, walletId);
    }

    /** Saldo que já existia: grava direto, sem passar pelos limites do crédito. */
    private void existingCredit(long amount) {
        jdbc.update("INSERT INTO lancamento (carteira_id, tipo, valor_centavos) VALUES (?, 'CREDITO', ?)", wallet, amount);
    }

    private UUID createUser(UserProfile profile) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO app_user (id, username, password_hash, profile, enabled) "
                + "VALUES (?, ?, 'x', ?, TRUE)", id, id + "@example.invalid", profile.name());
        return id;
    }

    private UUID createWallet(UUID id) {
        jdbc.update("INSERT INTO carteira (id, colaborador_id, categoria) VALUES (?, ?, 'REFEICAO')", id, collaborator);
        return id;
    }

    private String newKey() {
        return UUID.randomUUID().toString();
    }

    private String body(ResultActions response) throws Exception {
        return response(response).getContentAsString();
    }

    private MockHttpServletResponse response(ResultActions response) {
        return response.andReturn().getResponse();
    }

    private <T> List<T> together(List<Callable<T>> requests) throws Exception {
        CountDownLatch ready = new CountDownLatch(requests.size());
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(requests.size());
        try {
            List<Future<T>> futures = new ArrayList<>();
            for (Callable<T> request : requests) {
                futures.add(executor.submit(() -> {
                    ready.countDown();
                    if (!start.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("start timeout");
                    return request.call();
                }));
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            List<T> results = new ArrayList<>();
            for (Future<T> future : futures) results.add(future.get(20, TimeUnit.SECONDS));
            return results;
        } finally {
            start.countDown();
            executor.shutdownNow();
        }
    }

    private String bearer(UserProfile profile, UUID uid) {
        Instant now = Instant.now();
        JwtClaimsSet claims = JwtClaimsSet.builder().issuer("beneficios-api").subject("integration-test@example.invalid")
                .issuedAt(now).expiresAt(now.plusSeconds(600)).claim("perfil", profile.name()).claim("uid", uid.toString()).build();
        return "Bearer " + jwtEncoder.encode(JwtEncoderParameters.from(
                JwsHeader.with(MacAlgorithm.HS256).build(), claims)).getTokenValue();
    }
}
