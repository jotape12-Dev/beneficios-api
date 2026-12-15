package dev.jotape12.beneficios.attempt;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Grava evidência de tentativas DENTRO da transação do chamador (nunca abre transação própria).
 *
 * <p>Dois modos, por decisão do contrato M1 (docs/decisions-m0.md, item c):
 * <ul>
 *   <li><b>estrito</b> ({@link #recordDecision}, {@link #appendEvent}): usado junto de efeitos financeiros
 *   (débito, pendência, confirmação, estorno). Uma falha aborta a operação inteira — não existe
 *   aprovação gravada sem evidência nem evidência de aprovação sem commit;</li>
 *   <li><b>melhor esforço</b> ({@link #bestEffort}): para recusas e eventos só de auditoria. Usa um
 *   savepoint; em falha volta ao savepoint, incrementa {@code attempt_evidence_unavailable} e deixa o
 *   resultado de domínio seguir inalterado (mesmo 422, mesma contagem de OTP). Nenhum evento falso.</li>
 * </ul>
 */
@Component
public class AttemptRecorder {
    public static final String RULE_VERSION = "purchase-rules/1";
    private static final String SAVEPOINT = "attempt_evidence";
    private static final Logger log = LoggerFactory.getLogger(AttemptRecorder.class);

    private final JdbcTemplate jdbc;
    private final AttemptEvidenceMetrics metrics;

    public AttemptRecorder(JdbcTemplate jdbc, AttemptEvidenceMetrics metrics) {
        this.jdbc = jdbc;
        this.metrics = metrics;
    }

    /** Cria a tentativa e seu primeiro evento (sequência 1). */
    public UUID recordDecision(NewAttempt attempt) {
        UUID attemptId = UUID.randomUUID();
        Instant at = micros(attempt.occurredAt());
        jdbc.update("INSERT INTO tentativa_compra (id, estabelecimento_id, carteira_id, titular_id, valor_centavos, "
                        + "categoria_carteira, categoria_aceita, estado, motivo, compra_pendente_id, lancamento_id, "
                        + "versao, ocorrido_em, atualizado_em) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1, ?, ?)",
                attemptId, attempt.merchantId(), attempt.walletId(), attempt.ownerId(), attempt.amountCents(),
                attempt.walletCategory(), attempt.acceptedCategory(), attempt.status().name(),
                name(attempt.reason()), attempt.pendingId(), attempt.ledgerEntryId(), utc(at), utc(at));
        insertEvent(attemptId, 1, attempt.eventType(), attempt.status(), attempt.reason(),
                attempt.availableCentsAtDecision(), at);
        return attemptId;
    }

    /**
     * Acrescenta um evento à tentativa e, se {@code newStatus} não for nulo, atualiza a projeção.
     * A linha da tentativa é travada (FOR UPDATE) para a sequência ser estável sob concorrência.
     */
    public void appendEvent(UUID attemptId, AttemptEventType type, AttemptStatus eventStatus, AttemptReason reason,
            Long availableCents, AttemptStatus newStatus, AttemptReason newReason, Long ledgerEntryId,
            Long reversalLedgerEntryId, Instant occurredAt) {
        Instant at = micros(occurredAt);
        Integer version = jdbc.queryForObject("SELECT versao FROM tentativa_compra WHERE id = ? FOR UPDATE",
                Integer.class, attemptId);
        int sequence = version + 1;
        insertEvent(attemptId, sequence, type, eventStatus, reason, availableCents, at);
        if (newStatus != null) {
            jdbc.update("UPDATE tentativa_compra SET versao = ?, estado = ?, motivo = ?, atualizado_em = ?, "
                            + "lancamento_id = COALESCE(?, lancamento_id), "
                            + "estorno_lancamento_id = COALESCE(?, estorno_lancamento_id) WHERE id = ?",
                    sequence, newStatus.name(), name(newReason), utc(at), ledgerEntryId, reversalLedgerEntryId, attemptId);
        } else {
            jdbc.update("UPDATE tentativa_compra SET versao = ?, atualizado_em = ? WHERE id = ?", sequence, utc(at), attemptId);
        }
    }

    public Optional<UUID> attemptForPending(UUID pendingId) {
        List<UUID> ids = jdbc.query("SELECT id FROM tentativa_compra WHERE compra_pendente_id = ?",
                (result, row) -> result.getObject("id", UUID.class), pendingId);
        return ids.stream().findFirst();
    }

    public Optional<UUID> attemptForLedgerEntry(long ledgerEntryId) {
        List<UUID> ids = jdbc.query("SELECT id FROM tentativa_compra WHERE lancamento_id = ?",
                (result, row) -> result.getObject("id", UUID.class), ledgerEntryId);
        return ids.stream().findFirst();
    }

    /**
     * Executa a gravação num savepoint da transação corrente. Em falha de banco, desfaz só a evidência,
     * registra a métrica (sem dados pessoais) e devolve vazio; o resultado de domínio do chamador segue.
     */
    public <T> Optional<T> bestEffort(String kind, Supplier<T> write) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("bestEffort exige transação ativa do chamador");
        }
        // JpaTransactionManager não permite savepoint pela API do Spring; o SAVEPOINT SQL roda na MESMA
        // conexão vinculada à transação (JdbcTemplate participa dela) e tem o mesmo efeito no PostgreSQL.
        jdbc.execute("SAVEPOINT " + SAVEPOINT);
        try {
            T value = write.get();
            jdbc.execute("RELEASE SAVEPOINT " + SAVEPOINT);
            return Optional.ofNullable(value);
        } catch (DataAccessException exception) {
            jdbc.execute("ROLLBACK TO SAVEPOINT " + SAVEPOINT);
            jdbc.execute("RELEASE SAVEPOINT " + SAVEPOINT);
            metrics.evidenceUnavailable();
            log.warn("attempt_evidence_unavailable kind={} cause={}", kind, exception.getClass().getSimpleName());
            return Optional.empty();
        }
    }

    private void insertEvent(UUID attemptId, int sequence, AttemptEventType type, AttemptStatus status,
            AttemptReason reason, Long availableCents, Instant at) {
        jdbc.update("INSERT INTO tentativa_evento (id, tentativa_id, sequencia, tipo, estado, motivo, regra_versao, "
                        + "saldo_disponivel_centavos, ocorrido_em) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                UUID.randomUUID(), attemptId, sequence, type.name(), status.name(), name(reason), RULE_VERSION,
                reason == AttemptReason.INSUFFICIENT_FUNDS ? availableCents : null, utc(at));
    }

    private static String name(Enum<?> value) { return value == null ? null : value.name(); }
    private static Instant micros(Instant value) { return value.truncatedTo(ChronoUnit.MICROS); }
    private static OffsetDateTime utc(Instant value) { return value.atOffset(ZoneOffset.UTC); }

    public record NewAttempt(UUID merchantId, UUID walletId, UUID ownerId, long amountCents, String walletCategory,
            String acceptedCategory, AttemptStatus status, AttemptReason reason, AttemptEventType eventType,
            Long availableCentsAtDecision, UUID pendingId, Long ledgerEntryId, Instant occurredAt) { }
}
