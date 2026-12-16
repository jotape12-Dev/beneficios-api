package dev.jotape12.beneficios.attempt;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.InputStream;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.yaml.snakeyaml.Yaml;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Teste de contrato: (1) respostas REAIS validadas contra os schemas de
 * src/test/resources/contracts/java-attempts.openapi.yaml (cópia byte a byte do contrato aprovado em
 * benefits-intelligence main, sha256 8d926185…); (2) o OpenAPI gerado pelo springdoc declara as mesmas rotas,
 * parâmetros, códigos de resposta e campos.
 */
@Testcontainers
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("local")
@Import(AttemptTestSupport.MutableClockConfig.class)
class AttemptContractTest {
    private static final String LIST = "/carteiras/me/tentativas";
    private static final String DETAIL = "/carteiras/me/tentativas/{attemptId}";

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("DB_URL", POSTGRES::getJdbcUrl);
        registry.add("DB_USERNAME", POSTGRES::getUsername);
        registry.add("DB_PASSWORD", POSTGRES::getPassword);
        registry.add("JWT_SECRET", () -> AttemptTestSupport.JWT_SECRET);
        registry.add("COMPRA_OTP_KEY", () -> AttemptTestSupport.OTP_KEY);
    }

    private static Map<String, Object> contract;

    @Autowired MockMvc http;
    @Autowired JdbcTemplate jdbc;
    @Autowired JwtEncoder jwtEncoder;
    @Autowired JsonMapper json;
    @Autowired AttemptTestSupport.MutableClock clock;

    @BeforeAll
    @SuppressWarnings("unchecked")
    static void loadContract() throws Exception {
        try (InputStream in = AttemptContractTest.class.getResourceAsStream("/contracts/java-attempts.openapi.yaml")) {
            contract = new Yaml().load(in);
        }
    }

    @Test
    void realResponsesConformToTheApprovedContract() throws Exception {
        AttemptTestSupport t = new AttemptTestSupport(http, jdbc, jwtEncoder);
        UUID owner = t.collaborator();
        UUID meal = t.wallet(owner, "REFEICAO");
        UUID mealShop = t.establishment("REFEICAO");
        UUID foodShop = t.establishment("ALIMENTACAO");
        t.credit(meal, 25_000);
        t.purchase(mealShop, "c-approved", meal, 1_500);
        t.purchase(mealShop, "c-balance", meal, 99_000);
        t.purchase(foodShop, "c-category", meal, 100);
        t.purchase(mealShop, "c-pending", meal, 20_000);
        clock.advance(Duration.ofMinutes(6));

        JsonNode page = json.readTree(t.listAttempts(owner, null).andExpect(status().isOk()).andReturn()
                .getResponse().getContentAsString());
        validate(page, schema("AttemptPage"), "$");
        assertThat(page.path("items").size()).isEqualTo(4);
        Set<String> seen = new HashSet<>();
        for (JsonNode item : page.path("items")) {
            JsonNode detail = json.readTree(t.attempt(owner, item.path("attemptId").asString()).andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString());
            validate(detail, schema("AttemptDetail"), "$");
            seen.add(detail.path("status").asString() + "/" + detail.path("statusSource").asString());
        }
        assertThat(seen).contains("APPROVED/RECORDED", "DECLINED/RECORDED", "EXPIRED/PROJECTED_EXPIRY");

        JsonNode notFound = json.readTree(t.attempt(owner, UUID.randomUUID()).andExpect(status().isNotFound())
                .andReturn().getResponse().getContentAsString());
        validate(notFound, schema("Problem"), "$");
        JsonNode badRequest = json.readTree(t.listAttempts(owner, "limit=99").andExpect(status().isBadRequest())
                .andReturn().getResponse().getContentAsString());
        validate(badRequest, schema("Problem"), "$");
    }

    @Test
    @SuppressWarnings("unchecked")
    void springdocDeclaresTheSameRoutesParametersResponsesAndFields() throws Exception {
        JsonNode generated = json.readTree(http.perform(get("/v3/api-docs")).andExpect(status().isOk()).andReturn()
                .getResponse().getContentAsString());
        Map<String, Object> paths = (Map<String, Object>) contract.get("paths");
        for (String path : List.of(LIST, DETAIL)) {
            Map<String, Object> expected = (Map<String, Object>) ((Map<String, Object>) paths.get(path)).get("get");
            JsonNode actual = generated.path("paths").path(path).path("get");
            assertThat(actual.isMissingNode()).as("springdoc publica %s", path).isFalse();
            assertThat(actual.path("operationId").asString()).isEqualTo(expected.get("operationId"));
            assertThat(names(actual.path("responses"))).as("códigos de %s", path)
                    .isEqualTo(new LinkedHashSet<>(((Map<String, Object>) expected.get("responses")).keySet()));
            Set<String> expectedParams = new LinkedHashSet<>();
            for (Map<String, Object> param : (List<Map<String, Object>>) expected.get("parameters")) {
                expectedParams.add(param.get("in") + ":" + param.get("name"));
            }
            Set<String> actualParams = new LinkedHashSet<>();
            actual.path("parameters").forEach(p -> actualParams.add(p.path("in").asString() + ":" + p.path("name").asString()));
            assertThat(actualParams).as("parâmetros de %s", path).isEqualTo(expectedParams);
        }
        JsonNode schemas = generated.path("components").path("schemas");
        for (String name : List.of("AttemptSummary", "AttemptDetail", "AttemptEvent", "AttemptPage")) {
            assertThat(names(schemas.path(name).path("properties"))).as("campos de %s", name)
                    .isEqualTo(contractProperties(schema(name)));
        }
    }

    // ---- validador mínimo de OpenAPI 3.0 (tipos, required, nullable, enum, additionalProperties, $ref, allOf) ----

    @SuppressWarnings("unchecked")
    private static Map<String, Object> schema(String name) {
        return (Map<String, Object>) ((Map<String, Object>) ((Map<String, Object>) contract.get("components"))
                .get("schemas")).get(name);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> resolve(Map<String, Object> schema) {
        Object ref = schema.get("$ref");
        if (ref == null) return schema;
        return schema(((String) ref).substring("#/components/schemas/".length()));
    }

    @SuppressWarnings("unchecked")
    private static Set<String> contractProperties(Map<String, Object> raw) {
        Map<String, Object> schema = resolve(raw);
        Set<String> names = new LinkedHashSet<>();
        if (schema.containsKey("allOf")) {
            for (Object part : (List<Object>) schema.get("allOf")) names.addAll(contractProperties((Map<String, Object>) part));
        }
        if (schema.containsKey("properties")) names.addAll(((Map<String, Object>) schema.get("properties")).keySet());
        return names;
    }

    @SuppressWarnings("unchecked")
    private static Set<String> required(Map<String, Object> raw) {
        Map<String, Object> schema = resolve(raw);
        Set<String> names = new LinkedHashSet<>();
        if (schema.containsKey("allOf")) {
            for (Object part : (List<Object>) schema.get("allOf")) names.addAll(required((Map<String, Object>) part));
        }
        if (schema.containsKey("required")) names.addAll((List<String>) schema.get("required"));
        return names;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> property(Map<String, Object> raw, String name) {
        Map<String, Object> schema = resolve(raw);
        if (schema.containsKey("properties")) {
            Object found = ((Map<String, Object>) schema.get("properties")).get(name);
            if (found != null) return (Map<String, Object>) found;
        }
        if (schema.containsKey("allOf")) {
            for (Object part : (List<Object>) schema.get("allOf")) {
                Map<String, Object> found = property((Map<String, Object>) part, name);
                if (found != null) return found;
            }
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private static void validate(JsonNode node, Map<String, Object> raw, String at) {
        Map<String, Object> schema = resolve(raw);
        if (node.isNull()) {
            assertThat(schema.get("nullable")).as("%s não é nullable", at).isEqualTo(Boolean.TRUE);
            return;
        }
        if (schema.containsKey("enum")) {
            List<String> allowed = new ArrayList<>();
            for (Object value : (List<Object>) schema.get("enum")) if (value != null) allowed.add(value.toString());
            assertThat(allowed).as("enum em %s", at).contains(node.asString());
        }
        boolean object = schema.containsKey("properties") || schema.containsKey("allOf") || "object".equals(schema.get("type"));
        if (object) {
            assertThat(node.isObject()).as("%s é objeto", at).isTrue();
            Set<String> declared = contractProperties(schema);
            for (String name : required(schema)) assertThat(node.has(name)).as("%s.%s é obrigatório", at, name).isTrue();
            // Estrito: o servidor não pode emitir campo fora do contrato (minimização), mesmo sem additionalProperties:false.
            if (!declared.isEmpty() && !Boolean.TRUE.equals(schema.get("additionalProperties"))) {
                for (String name : node.propertyNames()) {
                    assertThat(declared).as("campo %s.%s não está no contrato", at, name).contains(name);
                }
            }
            for (String name : node.propertyNames()) {
                Map<String, Object> child = property(schema, name);
                if (child != null) validate(node.get(name), child, at + "." + name);
            }
            return;
        }
        String type = (String) schema.get("type");
        if (type == null) return;
        switch (type) {
            case "string" -> {
                assertThat(node.isString()).as("%s é string", at).isTrue();
                if ("uuid".equals(schema.get("format"))) UUID.fromString(node.asString());
                if ("date-time".equals(schema.get("format"))) OffsetDateTime.parse(node.asString());
            }
            case "integer" -> {
                assertThat(node.isIntegralNumber()).as("%s é inteiro", at).isTrue();
                if (schema.get("minimum") instanceof Number min) assertThat(node.asLong()).isGreaterThanOrEqualTo(min.longValue());
                if (schema.get("maximum") instanceof Number max) assertThat(node.asLong()).isLessThanOrEqualTo(max.longValue());
            }
            case "array" -> {
                assertThat(node.isArray()).as("%s é array", at).isTrue();
                if (schema.get("maxItems") instanceof Number max) assertThat(node.size()).isLessThanOrEqualTo(max.intValue());
                int i = 0;
                for (JsonNode item : node) validate(item, (Map<String, Object>) schema.get("items"), at + "[" + i++ + "]");
            }
            default -> { }
        }
    }

    private static Set<String> names(JsonNode node) {
        Set<String> names = new LinkedHashSet<>();
        node.propertyNames().forEach(names::add);
        return names;
    }
}
