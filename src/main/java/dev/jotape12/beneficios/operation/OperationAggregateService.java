package dev.jotape12.beneficios.operation;

import dev.jotape12.beneficios.operation.OperationWindow.Counts;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Contagens por estabelecimento e hora. Cada tentativa conta uma vez, na hora em que foi decidida, com o resultado
 * que tinha no fim daquela hora. Assim, uma janela fechada não muda: a diferença entre duas consultas não revela
 * uma confirmação, expiração ou estorno posterior.
 */
@Service
public class OperationAggregateService {
    static final ZoneId ZONE = ZoneId.of("America/Sao_Paulo");
    private static final Duration HOUR = Duration.ofHours(1);
    /** Folga para transações que decidiram dentro da hora e ainda não confirmaram no banco. */
    private static final Duration SETTLING = Duration.ofMinutes(1);

    private static final String COUNTS = """
            WITH tentativa AS (
                SELECT id, estabelecimento_id,
                       floor(extract(epoch FROM ocorrido_em - CAST(? AS timestamptz)) / 3600)::int AS hora
                FROM tentativa_compra WHERE ocorrido_em >= ? AND ocorrido_em < ?
            ), resultado AS (
                SELECT t.estabelecimento_id, t.hora,
                       CASE WHEN inicial.estado = 'APPROVED' OR confirmada.id IS NOT NULL THEN 'APPROVED'
                            WHEN inicial.estado = 'PENDING_CONFIRMATION' THEN 'PENDING'
                            WHEN inicial.motivo IN ('INSUFFICIENT_FUNDS', 'CATEGORY_MISMATCH') THEN inicial.motivo
                            ELSE 'UNKNOWN' END AS tipo
                FROM tentativa t
                JOIN tentativa_evento inicial ON inicial.tentativa_id = t.id AND inicial.sequencia = 1
                LEFT JOIN tentativa_evento confirmada ON confirmada.tentativa_id = t.id AND confirmada.tipo = 'CONFIRMED'
                    AND confirmada.ocorrido_em < CAST(? AS timestamptz) + (t.hora + 1) * interval '1 hour'
            )
            SELECT estabelecimento_id, hora,
                   count(*) FILTER (WHERE tipo = 'APPROVED') AS aprovadas,
                   count(*) FILTER (WHERE tipo = 'INSUFFICIENT_FUNDS') AS saldo,
                   count(*) FILTER (WHERE tipo = 'CATEGORY_MISMATCH') AS categoria,
                   count(*) FILTER (WHERE tipo = 'PENDING') AS pendentes,
                   count(*) FILTER (WHERE tipo = 'UNKNOWN') AS outras
            FROM resultado GROUP BY estabelecimento_id, hora
            """;

    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final boolean includeCurrentHour;

    public OperationAggregateService(JdbcTemplate jdbc, Clock clock,
            @Value("${app.operacao.incluir-hora-em-curso:false}") boolean includeCurrentHour) {
        this.jdbc = jdbc;
        this.clock = clock;
        this.includeCurrentHour = includeCurrentHour;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public OperationDay day(LocalDate day) {
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        Instant dayStart = day.atStartOfDay(ZONE).toInstant();
        Instant dayEnd = day.plusDays(1).atStartOfDay(ZONE).toInstant();

        List<Instant> hours = new ArrayList<>();
        for (Instant start = dayStart; start.isBefore(dayEnd) && isVisible(start, now); start = start.plus(HOUR)) {
            hours.add(start);
        }
        List<OperationWindow> windows = new ArrayList<>();
        if (!hours.isEmpty()) {
            Map<Slot, Counts> counts = counts(dayStart, dayStart.plus(HOUR.multipliedBy(hours.size())));
            for (Merchant merchant : merchants()) {
                for (int hour = 0; hour < hours.size(); hour++) {
                    Instant start = hours.get(hour);
                    windows.add(OperationWindow.of(merchant.id(), merchant.category(), start, start.plus(HOUR), ZONE.getId(),
                            !isClosed(start, now), elapsedRatio(start, now),
                            counts.getOrDefault(new Slot(merchant.id(), hour), Counts.NONE)));
                }
            }
        }
        return new OperationDay(day, ZONE.getId(), now, windows);
    }

    private boolean isVisible(Instant start, Instant now) {
        return isClosed(start, now) || includeCurrentHour && !start.isAfter(now);
    }

    private static boolean isClosed(Instant start, Instant now) {
        return !start.plus(HOUR).plus(SETTLING).isAfter(now);
    }

    private static double elapsedRatio(Instant start, Instant now) {
        double ratio = (double) Duration.between(start, now).toMillis() / HOUR.toMillis();
        return Math.min(1.0, Math.floor(ratio * 10_000) / 10_000);
    }

    private Map<Slot, Counts> counts(Instant from, Instant to) {
        Map<Slot, Counts> counts = new HashMap<>();
        OffsetDateTime start = from.atOffset(ZoneOffset.UTC);
        jdbc.query(COUNTS, result -> {
            counts.put(new Slot(result.getObject("estabelecimento_id", UUID.class), result.getInt("hora")),
                    new Counts(result.getInt("aprovadas"), result.getInt("saldo"), result.getInt("categoria"),
                            result.getInt("pendentes"), result.getInt("outras")));
        }, start, start, to.atOffset(ZoneOffset.UTC), start);
        return counts;
    }

    private List<Merchant> merchants() {
        return jdbc.query("SELECT id, categoria FROM estabelecimento ORDER BY id",
                (result, row) -> new Merchant(result.getObject("id", UUID.class), result.getString("categoria")));
    }

    private record Slot(UUID merchantId, int hour) { }
    private record Merchant(UUID id, String category) { }
}
