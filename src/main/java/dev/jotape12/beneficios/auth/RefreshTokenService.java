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
 *
 * <p>AD22: toda operação que altera uma família (rotação, reuso, logout, usuário desabilitado)
 * primeiro lê a familia_id pelo hash SEM lock e toma {@code pg_advisory_xact_lock} da família,
 * ANTES de qualquer lock de linha. Assim a revogação da família enxerga o token que uma rotação
 * concorrente acabou de inserir. Este advisory (família) nunca é combinado com o advisory
 * estabelecimento|chave das compras.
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
    private final String lockTimeout;

    public RefreshTokenService(JdbcTemplate jdbc, Clock clock,
            @Value("${app.jwt.refresh-ttl:P7D}") Duration refreshTtl,
            @Value("${app.jwt.refresh-absolute-ttl:P30D}") Duration absoluteTtl,
            @Value("${app.wallet.lock-timeout:5s}") String lockTimeout) {
        if (absoluteTtl.compareTo(refreshTtl) < 0) {
            throw new IllegalStateException("app.jwt.refresh-absolute-ttl deve ser >= app.jwt.refresh-ttl");
        }
        this.jdbc = jdbc;
        this.clock = clock;
        this.refreshTtl = refreshTtl;
        this.absoluteTtl = absoluteTtl;
        this.lockTimeout = lockTimeout;
    }

    /** Abre uma nova família (login). Deve rodar na transação do chamador ou em uma própria. */
    @Transactional
    public Issued issueForLogin(UUID userId) {
        OffsetDateTime now = now();
        return insert(userId, UUID.randomUUID(), now, UUID.randomUUID(), now.plus(absoluteTtl));
    }

    @Transactional
    public Rotation rotate(String rawToken) {
        String hash = sha256Hex(rawToken);
        UUID family = familyOf(hash);
        if (family == null) {
            return new Rejected(); // inexistente: nada a revogar
        }
        lockFamily(family);
        OffsetDateTime now = now();
        List<Claimed> claimed = jdbc.query("""
                UPDATE refresh_token SET revogado_em = ?
                WHERE token_hash = ? AND revogado_em IS NULL AND expira_em > ?
                RETURNING id, usuario_id, familia_id, familia_expira_em
                """, (rs, i) -> new Claimed(rs.getObject("id", UUID.class),
                        rs.getObject("usuario_id", UUID.class), rs.getObject("familia_id", UUID.class),
                        rs.getObject("familia_expira_em", OffsetDateTime.class)),
                now, hash, now);
        if (claimed.isEmpty()) {
            revokeFamilyIfReused(hash, family, now);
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
        UUID family = familyOf(sha256Hex(rawToken));
        if (family == null) {
            return; // desconhecido: 204 sem revelar existência
        }
        lockFamily(family);
        revokeFamily(family, now());
    }

    private UUID familyOf(String hash) {
        List<UUID> families = jdbc.query("SELECT familia_id FROM refresh_token WHERE token_hash = ?",
                (rs, i) -> rs.getObject("familia_id", UUID.class), hash);
        return families.isEmpty() ? null : families.get(0);
    }

    /** Advisory da família, sempre antes de qualquer lock de linha; lock_timeout vira 503. */
    private void lockFamily(UUID family) {
        dev.jotape12.beneficios.wallet.PostgresLockTimeouts.configureLocalTimeout(jdbc, lockTimeout);
        try {
            jdbc.query("SELECT pg_advisory_xact_lock(?)", result -> { result.next(); return null; },
                    familyAdvisoryKey(family));
        } catch (org.springframework.dao.DataAccessException exception) {
            if (dev.jotape12.beneficios.wallet.PostgresLockTimeouts.causedByLockTimeout(exception)) {
                throw new dev.jotape12.beneficios.wallet.WalletLockTimeoutException();
            }
            throw exception;
        }
    }

    static long familyAdvisoryKey(UUID family) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(("refresh-familia|" + family).getBytes(StandardCharsets.UTF_8));
            return java.nio.ByteBuffer.wrap(digest, 0, Long.BYTES).getLong();
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }

    /** Reuso = o token existe e já estava revogado; expirado não revogado só é recusado. */
    private void revokeFamilyIfReused(String hash, UUID family, OffsetDateTime now) {
        Integer revoked = jdbc.queryForObject(
                "SELECT count(*) FROM refresh_token WHERE token_hash = ? AND revogado_em IS NOT NULL",
                Integer.class, hash);
        if (revoked != null && revoked > 0) {
            revokeFamily(family, now);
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

    /**
     * Truncado em microssegundos: o PostgreSQL ARREDONDA timestamptz para µs; sem truncar, o valor
     * devolvido ao cliente (e o min() do teto da família) poderia divergir 1 µs do gravado.
     */
    private OffsetDateTime now() {
        return OffsetDateTime.ofInstant(clock.instant().truncatedTo(java.time.temporal.ChronoUnit.MICROS), ZoneOffset.UTC);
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
