package dev.jotape12.beneficios.attempt;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import dev.jotape12.beneficios.user.UserProfile;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.UUID;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

/** Utilitários de teste das tentativas: dados 100% sintéticos, criados pelo próprio teste. */
final class AttemptTestSupport {
    static final String JWT_SECRET = "test-only-secret-with-at-least-48-bytes-long-for-hmac";
    static final String OTP_KEY = "test-only-otp-secret-different-and-at-least-32-bytes";

    private final MockMvc http;
    private final JdbcTemplate jdbc;
    private final JwtEncoder jwtEncoder;

    AttemptTestSupport(MockMvc http, JdbcTemplate jdbc, JwtEncoder jwtEncoder) {
        this.http = http;
        this.jdbc = jdbc;
        this.jwtEncoder = jwtEncoder;
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class MutableClockConfig {
        @Bean
        @Primary
        MutableClock attemptMutableClock() { return new MutableClock(); }
    }

    static final class MutableClock extends Clock {
        private volatile Instant now = Instant.now().plusNanos(789);
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
        void reset() { now = Instant.now().plusNanos(789); }
        void advance(Duration duration) { now = now.plus(duration); }
    }

    UUID collaborator() {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO app_user (id, username, password_hash, profile, enabled) VALUES (?, ?, 'x', 'COLABORADOR', TRUE)",
                id, id + "@example.invalid");
        return id;
    }

    UUID establishment(String category) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO app_user (id, username, password_hash, profile, enabled) VALUES (?, ?, 'x', 'ESTABELECIMENTO', TRUE)",
                id, id + "@example.invalid");
        jdbc.update("INSERT INTO estabelecimento (id, categoria) VALUES (?, ?)", id, category);
        return id;
    }

    UUID wallet(UUID owner, String category) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO carteira (id, colaborador_id, categoria) VALUES (?, ?, ?)", id, owner, category);
        return id;
    }

    void credit(UUID wallet, long amount) {
        jdbc.update("INSERT INTO lancamento (carteira_id, tipo, valor_centavos) VALUES (?, 'CREDITO', ?)", wallet, amount);
    }

    long balance(UUID wallet) {
        return jdbc.queryForObject("SELECT COALESCE(SUM(CASE WHEN tipo IN ('CREDITO','ESTORNO') THEN valor_centavos "
                + "ELSE -valor_centavos END),0) FROM lancamento WHERE carteira_id = ?", Long.class, wallet);
    }

    int debits(UUID wallet) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM lancamento WHERE carteira_id = ? AND tipo = 'DEBITO'", Integer.class, wallet);
    }

    int attempts(UUID wallet) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM tentativa_compra WHERE carteira_id = ?", Integer.class, wallet);
    }

    int events(UUID wallet) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM tentativa_evento e JOIN tentativa_compra t ON t.id = e.tentativa_id "
                + "WHERE t.carteira_id = ?", Integer.class, wallet);
    }

    ResultActions purchase(UUID establishment, String key, UUID wallet, long amount) throws Exception {
        return http.perform(post("/compras").header("Authorization", bearer(UserProfile.ESTABELECIMENTO, establishment))
                .header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON)
                .content("{\"carteiraId\":\"" + wallet + "\",\"valorCentavos\":" + amount + "}"));
    }

    ResultActions confirm(UUID establishment, UUID pendingId, String code) throws Exception {
        return http.perform(post("/compras/" + pendingId + "/confirmar")
                .header("Authorization", bearer(UserProfile.ESTABELECIMENTO, establishment))
                .contentType(MediaType.APPLICATION_JSON).content("{\"codigo\":\"" + code + "\"}"));
    }

    ResultActions reverse(UUID establishment, long ledgerEntryId) throws Exception {
        return http.perform(post("/compras/" + ledgerEntryId + "/estorno")
                .header("Authorization", bearer(UserProfile.ESTABELECIMENTO, establishment)));
    }

    ResultActions listAttempts(UUID owner, String query) throws Exception {
        return http.perform(get("/carteiras/me/tentativas" + (query == null ? "" : "?" + query))
                .header("Authorization", bearer(UserProfile.COLABORADOR, owner)));
    }

    ResultActions attempt(UUID owner, Object attemptId) throws Exception {
        return http.perform(get("/carteiras/me/tentativas/" + attemptId)
                .header("Authorization", bearer(UserProfile.COLABORADOR, owner)));
    }

    ResultActions confirmations(UUID owner) throws Exception {
        return http.perform(get("/carteiras/me/confirmacoes").header("Authorization", bearer(UserProfile.COLABORADOR, owner)));
    }

    UUID onlyAttempt(UUID wallet) {
        return jdbc.queryForObject("SELECT id FROM tentativa_compra WHERE carteira_id = ?", UUID.class, wallet);
    }

    String bearer(UserProfile profile, UUID uid) {
        Instant now = Instant.now();
        JwtClaimsSet claims = JwtClaimsSet.builder().issuer("beneficios-api").subject("attempt-test@example.invalid")
                .issuedAt(now).expiresAt(now.plusSeconds(600)).claim("perfil", profile.name()).claim("uid", uid.toString()).build();
        return "Bearer " + jwtEncoder.encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(), claims))
                .getTokenValue();
    }
}
