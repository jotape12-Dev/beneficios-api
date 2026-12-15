package dev.jotape12.beneficios.auth;

import dev.jotape12.beneficios.user.UserProfile;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Refresh tokens opacos (256 bits, SecureRandom), guardados só como SHA-256.
 *
 * <p>D1: nenhum método aqui lança exceção para sinalizar token inválido. O resultado é devolvido
 * como valor ({@link Rotation}) e a tradução em 401 acontece FORA da transação, em
 * {@link AuthService}; assim a revogação da família por reuso é confirmada (commit) e não
 * desfeita por rollback.
 *
 * <p>D2: a rotação usa UPDATE condicional atômico. Duas requisições concorrentes com o mesmo
 * refresh: uma vence; a outra vê a linha já revogada, é tratada como reuso e revoga a família
 * inteira (inclusive o par novo da vencedora). Política conservadora, documentada no README.
 */
@Service
public class RefreshTokenService {
    private static final SecureRandom RANDOM = new SecureRandom();

    public sealed interface Rotation permits Rotated, Rejected { }

    public record Rotated(UUID userId, String username, UserProfile profile,
            String refreshToken, Instant refreshExpiresAt) implements Rotation {
        @Override
        public String toString() { return "Rotated[userId=" + userId + ", refreshToken=<redacted>]"; }
    }

    public record Rejected() implements Rotation { }

    public record Issued(String token, Instant expiresAt) {
        @Override
        public String toString() { return "Issued[token=<redacted>, expiresAt=" + expiresAt + "]"; }
    }

    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final Duration refreshTtl;
    private final Duration absoluteTtl;

    public RefreshTokenService(JdbcTemplate jdbc, Clock clock,
            @Value("${app.jwt.refresh-ttl:P7D}") Duration refreshTtl,
            @Value("${app.jwt.refresh-absolute-ttl:P30D}") Duration absoluteTtl) {
        if (absoluteTtl.compareTo(refreshTtl) < 0) {
            throw new IllegalStateException("app.jwt.refresh-absolute-ttl deve ser >= app.jwt.refresh-ttl");
        }
        this.jdbc = jdbc;
        this.clock = clock;
        this.refreshTtl = refreshTtl;
        this.absoluteTtl = absoluteTtl;
    }

    /** Abre uma nova família (login). Deve rodar na transação do chamador ou em uma própria. */
    @Transactional
    public Issued issueForLogin(UUID userId) {
        OffsetDateTime now = now();
        return insert(userId, UUID.randomUUID(), now, UUID.randomUUID(), now.plus(absoluteTtl));
    }

    @Transactional
    public Rotation rotate(String rawToken) {
        OffsetDateTime now = now();
        String hash = sha256Hex(rawToken);
        List<Claimed> claimed = jdbc.query("""
                UPDATE refresh_token SET revogado_em = ?
                WHERE token_hash = ? AND revogado_em IS NULL AND expira_em > ?
                RETURNING id, usuario_id, familia_id, familia_expira_em
                """, (rs, i) -> new Claimed(rs.getObject("id", UUID.class),
                        rs.getObject("usuario_id", UUID.class), rs.getObject("familia_id", UUID.class),
                        rs.getObject("familia_expira_em", OffsetDateTime.class)),
                now, hash, now);
        if (claimed.isEmpty()) {
            revokeFamilyIfReused(hash, now);
            return new Rejected();
        }
        Claimed old = claimed.get(0);
        List<UserRow> users = jdbc.query(
                "SELECT username, profile, enabled FROM app_user WHERE id = ?",
                (rs, i) -> new UserRow(rs.getString("username"), UserProfile.valueOf(rs.getString("profile")),
                        rs.getBoolean("enabled")), old.userId());
        if (users.isEmpty() || !users.get(0).enabled()) {
            revokeFamily(old.familyId(), now);
            return new Rejected();
        }
        UUID newId = UUID.randomUUID();
        Issued issued = insert(old.userId(), old.familyId(), now, newId, old.familyExpiresAt());
        jdbc.update("UPDATE refresh_token SET substituido_por = ? WHERE id = ?", newId, old.id());
        UserRow user = users.get(0);
        return new Rotated(old.userId(), user.username(), user.profile(), issued.token(), issued.expiresAt());
    }

    /** Logout: revoga a família do token informado; idempotente e sem revelar existência. */
    @Transactional
    public void logout(String rawToken) {
        OffsetDateTime now = now();
        jdbc.update("""
                UPDATE refresh_token SET revogado_em = ?
                WHERE revogado_em IS NULL
                  AND familia_id = (SELECT familia_id FROM refresh_token WHERE token_hash = ?)
                """, now, sha256Hex(rawToken));
    }

    private void revokeFamilyIfReused(String hash, OffsetDateTime now) {
        List<UUID> reused = jdbc.query(
                "SELECT familia_id FROM refresh_token WHERE token_hash = ? AND revogado_em IS NOT NULL",
                (rs, i) -> rs.getObject("familia_id", UUID.class), hash);
        if (!reused.isEmpty()) {
            revokeFamily(reused.get(0), now);
        }
    }

    private void revokeFamily(UUID familyId, OffsetDateTime now) {
        jdbc.update("UPDATE refresh_token SET revogado_em = ? WHERE familia_id = ? AND revogado_em IS NULL",
                now, familyId);
    }

    /** expira_em = min(agora + refresh-ttl, teto absoluto da família). */
    private Issued insert(UUID userId, UUID familyId, OffsetDateTime now, UUID id, OffsetDateTime familyExpiresAt) {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        String raw = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        OffsetDateTime candidate = now.plus(refreshTtl);
        OffsetDateTime expiresAt = candidate.isAfter(familyExpiresAt) ? familyExpiresAt : candidate;
        jdbc.update("""
                INSERT INTO refresh_token (id, usuario_id, familia_id, token_hash, criado_em, expira_em, familia_expira_em)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """, id, userId, familyId, sha256Hex(raw), now, expiresAt, familyExpiresAt);
        return new Issued(raw, expiresAt.toInstant());
    }

    private OffsetDateTime now() {
        return OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
    }

    static String sha256Hex(String value) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }

    private record Claimed(UUID id, UUID userId, UUID familyId, OffsetDateTime familyExpiresAt) { }

    private record UserRow(String username, UserProfile profile, boolean enabled) { }
}
