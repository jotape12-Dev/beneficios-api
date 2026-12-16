package dev.jotape12.beneficios.attempt;

import dev.jotape12.beneficios.wallet.PostgresLockTimeouts;
import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Leitura de tentativas do titular autenticado. SOMENTE LEITURA: diferente de /carteiras/me/confirmacoes,
 * nunca grava EXPIRADA. O estado efetivo é projetado com a mesma regra do Java
 * ({@code expira_em <= agora}, Clock injetado) e marcado em {@code statusSource}/{@code asOf}.
 */
@Service
public class AttemptQueryService {
    static final Duration MAX_WINDOW = Duration.ofDays(30);
    static final int DEFAULT_LIMIT = 20;
    static final int MAX_LIMIT = 50;
    private static final String CURSOR_PREFIX = "v1:";

    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final String lockTimeout;

    public AttemptQueryService(JdbcTemplate jdbc, Clock clock, @Value("${app.wallet.lock-timeout:5s}") String lockTimeout) {
        this.jdbc = jdbc;
        this.clock = clock;
        this.lockTimeout = lockTimeout;
    }

    @Transactional(readOnly = true)
    public AttemptPage list(UUID ownerId, String fromParam, String toParam, String cursorParam, Integer limitParam) {
        Instant now = micros(clock.instant());
        // Padrão "agora" com fim EXCLUSIVO: +1 µs para incluir o que foi decidido no mesmo microssegundo da leitura.
        Instant to = toParam == null ? now.plus(1, ChronoUnit.MICROS) : parseInstant(toParam);
        Instant from = fromParam == null ? to.minus(MAX_WINDOW) : parseInstant(fromParam);
        int limit = limitParam == null ? DEFAULT_LIMIT : limitParam;
        if (!from.isBefore(to) || Duration.between(from, to).compareTo(MAX_WINDOW) > 0
                || limit < 1 || limit > MAX_LIMIT) {
            throw new InvalidAttemptQueryException();
        }
        Cursor cursor = cursorParam == null ? null : decodeCursor(cursorParam);

        StringBuilder sql = new StringBuilder(BASE_SELECT)
                .append(" WHERE t.titular_id = ? AND t.ocorrido_em >= ? AND t.ocorrido_em < ?");
        List<Object> args = new ArrayList<>(List.of(ownerId, utc(from), utc(to)));
        if (cursor != null) {
            sql.append(" AND (t.ocorrido_em, t.id) < (?, ?)");
            args.add(utc(cursor.occurredAt()));
            args.add(cursor.attemptId());
        }
        sql.append(" ORDER BY t.ocorrido_em DESC, t.id DESC LIMIT ?");
        args.add(limit + 1);

        List<Row> rows = read(() -> jdbc.query(sql.toString(), (result, n) -> row(result), args.toArray()));
        String nextCursor = null;
        if (rows.size() > limit) {
            rows = rows.subList(0, limit);
            Row last = rows.get(limit - 1);
            nextCursor = encodeCursor(last.occurredAt(), last.attemptId());
        }
        List<AttemptSummary> items = rows.stream().map(row -> row.summary(now)).toList();
        return new AttemptPage(now, items, nextCursor);
    }

    @Transactional(readOnly = true)
    public AttemptDetail detail(UUID ownerId, String attemptIdParam) {
        UUID attemptId = parseUuidOrNotFound(attemptIdParam);
        Instant now = micros(clock.instant());
        List<Row> rows = read(() -> jdbc.query(BASE_SELECT + " WHERE t.id = ? AND t.titular_id = ?",
                (result, n) -> row(result), attemptId, ownerId));
        if (rows.isEmpty()) throw new AttemptNotFoundException(); // ausente OU alheia: mesmo 404
        Row row = rows.get(0);

        List<StoredEvent> stored = read(() -> jdbc.query("SELECT id, sequencia, tipo, estado, motivo, regra_versao, "
                        + "saldo_disponivel_centavos, ocorrido_em, registrado_em FROM tentativa_evento "
                        + "WHERE tentativa_id = ? ORDER BY sequencia",
                (result, n) -> new StoredEvent(new AttemptEvent(result.getObject("id", UUID.class),
                        result.getInt("sequencia"), AttemptEventType.valueOf(result.getString("tipo")),
                        AttemptStatus.valueOf(result.getString("estado")), reason(result.getString("motivo")),
                        instant(result, "ocorrido_em"), instant(result, "registrado_em")),
                        result.getString("regra_versao"), result.getObject("saldo_disponivel_centavos", Long.class)),
                attemptId));
        StoredEvent first = stored.isEmpty() ? null : stored.get(0);
        Long available = first != null && first.event().type() == AttemptEventType.DECIDED
                && first.event().reasonCode() == AttemptReason.INSUFFICIENT_FUNDS ? first.availableCents() : null;
        Projection projection = row.project(now);
        return new AttemptDetail(row.attemptId(), projection.status(), projection.reason(), row.occurredAt(),
                row.amountCents(), row.currency(), row.walletCategory(), row.acceptedCategory(), row.merchantId(),
                row.version(), now, projection.source(), first == null ? null : first.ruleVersion(), available,
                row.ledgerEntryId(), row.reversalLedgerEntryId(), row.pendingExpiresAt(),
                stored.stream().map(StoredEvent::event).toList());
    }

    private static final String BASE_SELECT = "SELECT t.id, t.estado, t.motivo, t.ocorrido_em, t.valor_centavos, t.moeda, "
            + "t.categoria_carteira, t.categoria_aceita, t.estabelecimento_id, t.versao, t.lancamento_id, "
            + "t.estorno_lancamento_id, p.estado AS pendente_estado, p.expira_em AS pendente_expira_em "
            + "FROM tentativa_compra t LEFT JOIN compra_pendente p ON p.id = t.compra_pendente_id";

    private <T> T read(java.util.function.Supplier<T> query) {
        try {
            PostgresLockTimeouts.configureLocalTimeout(jdbc, lockTimeout);
            return query.get();
        } catch (DataAccessException exception) {
            if (PostgresLockTimeouts.causedByLockTimeout(exception)) throw new AttemptEvidenceUnavailableException();
            throw exception;
        }
    }

    private Row row(ResultSet result) throws SQLException {
        return new Row(result.getObject("id", UUID.class), AttemptStatus.valueOf(result.getString("estado")),
                reason(result.getString("motivo")), instant(result, "ocorrido_em"), result.getLong("valor_centavos"),
                result.getString("moeda").trim(), result.getString("categoria_carteira"),
                result.getString("categoria_aceita"), result.getObject("estabelecimento_id", UUID.class),
                result.getInt("versao"), result.getObject("lancamento_id", Long.class),
                result.getObject("estorno_lancamento_id", Long.class), result.getString("pendente_estado"),
                result.getObject("pendente_expira_em") == null ? null : instant(result, "pendente_expira_em"));
    }

    private record Row(UUID attemptId, AttemptStatus status, AttemptReason reason, Instant occurredAt, long amountCents,
            String currency, String walletCategory, String acceptedCategory, UUID merchantId, int version,
            Long ledgerEntryId, Long reversalLedgerEntryId, String pendingState, Instant pendingExpiresAt) {

        /** A fonte de verdade da pendência é compra_pendente; a projeção nunca contradiz o domínio. */
        Projection project(Instant now) {
            if (status == AttemptStatus.PENDING_CONFIRMATION && pendingState != null) {
                if ("EXPIRADA".equals(pendingState)) {
                    return new Projection(AttemptStatus.EXPIRED, AttemptReason.CONFIRMATION_EXPIRED, "RECORDED");
                }
                if ("ESGOTADA".equals(pendingState)) {
                    return new Projection(AttemptStatus.EXHAUSTED, AttemptReason.CONFIRMATION_ATTEMPTS_EXHAUSTED, "RECORDED");
                }
                if ("PENDENTE".equals(pendingState) && !pendingExpiresAt.isAfter(now)) {
                    return new Projection(AttemptStatus.EXPIRED, AttemptReason.CONFIRMATION_EXPIRED, "PROJECTED_EXPIRY");
                }
            }
            return new Projection(status, reason, "RECORDED");
        }

        AttemptSummary summary(Instant now) {
            Projection projection = project(now);
            return new AttemptSummary(attemptId, projection.status(), projection.reason(), occurredAt, amountCents,
                    currency, walletCategory, acceptedCategory, merchantId, version);
        }
    }

    private record Projection(AttemptStatus status, AttemptReason reason, String source) { }
    private record StoredEvent(AttemptEvent event, String ruleVersion, Long availableCents) { }
    private record Cursor(Instant occurredAt, UUID attemptId) { }

    static String encodeCursor(Instant occurredAt, UUID attemptId) {
        long micros = Math.addExact(Math.multiplyExact(occurredAt.getEpochSecond(), 1_000_000L), occurredAt.getNano() / 1_000L);
        String raw = CURSOR_PREFIX + micros + ":" + attemptId;
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw.getBytes(StandardCharsets.US_ASCII));
    }

    private static Cursor decodeCursor(String value) {
        try {
            if (value.isEmpty() || value.length() > 200) throw new IllegalArgumentException();
            String raw = new String(Base64.getUrlDecoder().decode(value), StandardCharsets.US_ASCII);
            if (!raw.startsWith(CURSOR_PREFIX)) throw new IllegalArgumentException();
            String[] parts = raw.substring(CURSOR_PREFIX.length()).split(":", -1);
            if (parts.length != 2) throw new IllegalArgumentException();
            long micros = Long.parseLong(parts[0]);
            UUID id = UUID.fromString(parts[1]);
            if (!id.toString().equals(parts[1])) throw new IllegalArgumentException();
            return new Cursor(Instant.EPOCH.plus(micros, ChronoUnit.MICROS), id);
        } catch (IllegalArgumentException | ArithmeticException exception) {
            throw new InvalidAttemptQueryException();
        }
    }

    private static Instant parseInstant(String value) {
        try {
            return micros(OffsetDateTime.parse(value).toInstant());
        } catch (DateTimeParseException exception) {
            throw new InvalidAttemptQueryException();
        }
    }

    private static UUID parseUuidOrNotFound(String value) {
        try {
            UUID id = UUID.fromString(value);
            if (!id.toString().equalsIgnoreCase(value)) throw new AttemptNotFoundException();
            return id;
        } catch (IllegalArgumentException exception) {
            throw new AttemptNotFoundException(); // id malformado = ausente (mesmo 404)
        }
    }

    private static AttemptReason reason(String value) { return value == null ? null : AttemptReason.valueOf(value); }
    private static Instant instant(ResultSet result, String column) throws SQLException {
        return result.getObject(column, OffsetDateTime.class).toInstant();
    }
    private static Instant micros(Instant value) { return value.truncatedTo(ChronoUnit.MICROS); }
    private static OffsetDateTime utc(Instant value) { return value.atOffset(ZoneOffset.UTC); }
}
