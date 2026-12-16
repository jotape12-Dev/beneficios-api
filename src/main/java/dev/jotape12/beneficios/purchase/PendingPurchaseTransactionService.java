package dev.jotape12.beneficios.purchase;

import dev.jotape12.beneficios.attempt.AttemptEventType;
import dev.jotape12.beneficios.attempt.AttemptReason;
import dev.jotape12.beneficios.attempt.AttemptRecorder;
import dev.jotape12.beneficios.attempt.AttemptStatus;
import dev.jotape12.beneficios.wallet.BalanceAmounts;
import dev.jotape12.beneficios.wallet.PostgresLockTimeouts;
import dev.jotape12.beneficios.wallet.WalletLockTimeoutException;
import dev.jotape12.beneficios.wallet.WalletNotFoundException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

@Service
public class PendingPurchaseTransactionService {
    private final JdbcTemplate jdbc;
    private final JsonMapper jsonMapper;
    private final OtpCodeGenerator otp;
    private final Clock clock;
    private final String lockTimeout;
    private final int maxAttempts;
    private final AttemptRecorder attempts;

    public PendingPurchaseTransactionService(JdbcTemplate jdbc, JsonMapper jsonMapper, OtpCodeGenerator otp,
            Clock clock, AttemptRecorder attempts, @Value("${app.wallet.lock-timeout:5s}") String lockTimeout,
            @Value("${app.compra.otp-max-tentativas:3}") int maxAttempts) {
        this.jdbc = jdbc;
        this.jsonMapper = jsonMapper;
        this.otp = otp;
        this.clock = clock;
        this.lockTimeout = lockTimeout;
        this.maxAttempts = maxAttempts;
        this.attempts = attempts;
        if (maxAttempts < 1 || maxAttempts > 3) {
            throw new IllegalStateException("app.compra.otp-max-tentativas deve estar entre 1 e 3");
        }
    }

    /** Retorna estado em vez de lançar erros que precisam persistir tentativas/expiração (D1). */
    @Transactional
    public ConfirmationResult confirm(UUID establishmentId, UUID pendingId, String suppliedCode) {
        List<PendingIdentity> identities = jdbc.query("SELECT estabelecimento_id, chave_idempotencia "
                        + "FROM compra_pendente WHERE id = ?",
                (result, row) -> new PendingIdentity(result.getObject("estabelecimento_id", UUID.class),
                        result.getString("chave_idempotencia")), pendingId);
        if (identities.isEmpty()) return new ConfirmationResult.NotFound();

        PendingIdentity identity = identities.get(0);
        PostgresLockTimeouts.configureLocalTimeout(jdbc, lockTimeout);
        acquireAdvisory(identity.establishmentId(), identity.key());
        List<PendingPurchase> rows;
        try {
            rows = jdbc.query("SELECT id, estabelecimento_id, criado_por, carteira_id, "
                            + "valor_centavos, chave_idempotencia, hash_sha256, criado_em, expira_em, tentativas, estado "
                            + "FROM compra_pendente WHERE id = ? FOR UPDATE",
                    (result, row) -> new PendingPurchase(result.getObject("id", UUID.class),
                            result.getObject("estabelecimento_id", UUID.class), result.getObject("criado_por", UUID.class),
                            result.getObject("carteira_id", UUID.class), result.getLong("valor_centavos"),
                            result.getString("chave_idempotencia"), result.getString("hash_sha256"),
                            result.getObject("criado_em", OffsetDateTime.class).toInstant(),
                            result.getObject("expira_em", OffsetDateTime.class).toInstant(), result.getInt("tentativas"),
                            result.getString("estado")), pendingId);
        } catch (DataAccessException exception) {
            if (PostgresLockTimeouts.causedByLockTimeout(exception)) throw new WalletLockTimeoutException();
            throw exception;
        }
        if (rows.isEmpty()) return new ConfirmationResult.NotFound();
        PendingPurchase pending = rows.get(0);

        if (!pending.establishmentId().equals(establishmentId)) return new ConfirmationResult.Forbidden();
        Instant now = micros(clock.instant());
        if ("ESGOTADA".equals(pending.state())) return new ConfirmationResult.Exhausted();
        if (!"PENDENTE".equals(pending.state())) return new ConfirmationResult.Expired();
        if (!pending.expiresAt().isAfter(now)) {
            int expired = jdbc.update("UPDATE compra_pendente SET estado = 'EXPIRADA' WHERE id = ? AND estado = 'PENDENTE'", pendingId);
            if (expired == 1) recordExpired(pendingId, now);
            return new ConfirmationResult.Expired();
        }

        String expected = otp.derive(pending.id(), pending.walletId(), pending.createdAt());
        if (!MessageDigest.isEqual(expected.getBytes(StandardCharsets.US_ASCII),
                suppliedCode.getBytes(StandardCharsets.US_ASCII))) {
            int attempts = pending.attempts() + 1;
            String nextState = attempts >= maxAttempts ? "ESGOTADA" : "PENDENTE";
            jdbc.update("UPDATE compra_pendente SET tentativas = ?, estado = ? WHERE id = ?",
                    attempts, nextState, pendingId);
            boolean exhausted = "ESGOTADA".equals(nextState);
            // Evidência só de auditoria: nunca contém o código; falha não desfaz a contagem de tentativas.
            this.attempts.attemptForPending(pendingId).ifPresent(attemptId -> this.attempts.bestEffort(
                    "confirmation-wrong-code", () -> {
                        this.attempts.appendEvent(attemptId, AttemptEventType.CONFIRMATION_FAILED,
                                AttemptStatus.PENDING_CONFIRMATION, AttemptReason.CONFIRMATION_CODE_INVALID, null,
                                null, null, null, null, now);
                        if (exhausted) {
                            this.attempts.appendEvent(attemptId, AttemptEventType.EXHAUSTED, AttemptStatus.EXHAUSTED,
                                    AttemptReason.CONFIRMATION_ATTEMPTS_EXHAUSTED, null, AttemptStatus.EXHAUSTED,
                                    AttemptReason.CONFIRMATION_ATTEMPTS_EXHAUSTED, null, null, now);
                        }
                        return attemptId;
                    }));
            return new ConfirmationResult.WrongCode();
        }

        List<UUID> wallets;
        try {
            wallets = jdbc.query("SELECT id FROM carteira WHERE id = ? FOR UPDATE",
                    (result, row) -> result.getObject("id", UUID.class), pending.walletId());
        } catch (DataAccessException exception) {
            if (PostgresLockTimeouts.causedByLockTimeout(exception)) throw new WalletLockTimeoutException();
            throw exception;
        }
        if (wallets.isEmpty()) throw new WalletNotFoundException();
        BigDecimal balanceTotal = jdbc.queryForObject("SELECT COALESCE(SUM(CASE WHEN tipo IN ('CREDITO','ESTORNO') "
                        + "THEN valor_centavos WHEN tipo='DEBITO' THEN -valor_centavos ELSE 0 END),0) "
                        + "FROM lancamento WHERE carteira_id = ?", BigDecimal.class, pending.walletId());
        long available = BalanceAmounts.exactLong(balanceTotal);
        if (pending.amount() > available) {
            // Decisão (a): evento DECLINED/INSUFFICIENT_FUNDS; a tentativa CONTINUA PENDING_CONFIRMATION.
            attempts.attemptForPending(pendingId).ifPresent(attemptId -> attempts.bestEffort("confirmation-declined",
                    () -> {
                        attempts.appendEvent(attemptId, AttemptEventType.CONFIRMATION_DECLINED, AttemptStatus.DECLINED,
                                AttemptReason.INSUFFICIENT_FUNDS, available, null, null, null, null, now);
                        return attemptId;
                    }));
            return new ConfirmationResult.Insufficient();
        }

        PurchaseReceipt receipt = jdbc.queryForObject("INSERT INTO lancamento "
                        + "(carteira_id, estabelecimento_id, tipo, valor_centavos) "
                        + "VALUES (?, ?, 'DEBITO', ?) RETURNING id, criado_em",
                (result, row) -> new PurchaseReceipt(result.getLong("id"), pending.walletId(), pending.amount(),
                        result.getObject("criado_em", OffsetDateTime.class).toInstant()),
                pending.walletId(), pending.establishmentId(), pending.amount());
        String body = serialize(receipt);
        jdbc.update("INSERT INTO compra_idempotencia "
                        + "(estabelecimento_id, idempotency_key, hash_sha256, status_code, response_body, lancamento_id) "
                        + "VALUES (?, ?, ?, 201, ?, ?)", pending.establishmentId(), pending.key(), pending.hash(), body,
                receipt.lancamentoId());
        jdbc.update("UPDATE compra_pendente SET estado = 'CONFIRMADA', lancamento_id = ?, confirmado_em = ? WHERE id = ?",
                receipt.lancamentoId(), timestamp(now), pendingId);
        // Estrito: a aprovação e sua evidência são confirmadas juntas ou nenhuma delas.
        attempts.attemptForPending(pendingId).ifPresent(attemptId -> attempts.appendEvent(attemptId,
                AttemptEventType.CONFIRMED, AttemptStatus.APPROVED, null, null, AttemptStatus.APPROVED, null,
                receipt.lancamentoId(), null, now));
        return new ConfirmationResult.Confirmed(body);
    }

    @Transactional
    public List<ConfirmationView> listForCollaborator(UUID collaboratorId) {
        PostgresLockTimeouts.configureLocalTimeout(jdbc, lockTimeout);
        try {
            return listForCollaboratorWithExpiration(collaboratorId);
        } catch (DataAccessException exception) {
            if (PostgresLockTimeouts.causedByLockTimeout(exception)) throw new WalletLockTimeoutException();
            throw exception;
        }
    }

    private List<ConfirmationView> listForCollaboratorWithExpiration(UUID collaboratorId) {
        Instant now = micros(clock.instant());
        List<UUID> expiredIds = jdbc.query("SELECT p.id FROM compra_pendente p "
                        + "JOIN carteira c ON c.id = p.carteira_id "
                        + "WHERE c.colaborador_id = ? AND p.estado = 'PENDENTE' AND p.expira_em <= ? "
                        + "ORDER BY p.id FOR UPDATE OF p SKIP LOCKED",
                (result, row) -> result.getObject("id", UUID.class), collaboratorId, timestamp(now));
        for (UUID expiredId : expiredIds) {
            int expired = jdbc.update("UPDATE compra_pendente SET estado = 'EXPIRADA' "
                    + "WHERE id = ? AND estado = 'PENDENTE' AND expira_em <= ?", expiredId, timestamp(now));
            if (expired == 1) recordExpired(expiredId, now);
        }
        return jdbc.query("SELECT p.id, p.estabelecimento_id, e.categoria, p.carteira_id, p.valor_centavos, "
                        + "p.criado_em, p.expira_em FROM compra_pendente p "
                        + "JOIN carteira c ON c.id = p.carteira_id "
                        + "JOIN estabelecimento e ON e.id = p.estabelecimento_id "
                        + "WHERE c.colaborador_id = ? AND p.estado = 'PENDENTE' AND p.expira_em > ? "
                        + "ORDER BY p.criado_em DESC, p.id DESC LIMIT 20",
                (result, row) -> {
                    UUID pendingId = result.getObject("id", UUID.class);
                    UUID walletId = result.getObject("carteira_id", UUID.class);
                    Instant createdAt = result.getObject("criado_em", OffsetDateTime.class).toInstant();
                    return new ConfirmationView(pendingId, result.getObject("estabelecimento_id", UUID.class),
                            result.getString("categoria"), result.getLong("valor_centavos"),
                            otp.derive(pendingId, walletId, createdAt),
                            result.getObject("expira_em", OffsetDateTime.class).toInstant());
                }, collaboratorId, timestamp(now));
    }

    private void recordExpired(UUID pendingId, Instant now) {
        attempts.attemptForPending(pendingId).ifPresent(attemptId -> attempts.bestEffort("pending-expired", () -> {
            attempts.appendEvent(attemptId, AttemptEventType.EXPIRED, AttemptStatus.EXPIRED,
                    AttemptReason.CONFIRMATION_EXPIRED, null, AttemptStatus.EXPIRED, AttemptReason.CONFIRMATION_EXPIRED,
                    null, null, now);
            return attemptId;
        }));
    }

    private void acquireAdvisory(UUID establishmentId, String key) {
        try {
            jdbc.query("SELECT pg_advisory_xact_lock(?)", result -> { result.next(); return null; },
                    PurchaseLockKeys.advisory(establishmentId, key));
        } catch (DataAccessException exception) {
            if (PostgresLockTimeouts.causedByLockTimeout(exception)) throw new WalletLockTimeoutException();
            throw exception;
        }
    }

    private String serialize(Object value) {
        try {
            return jsonMapper.writeValueAsString(value);
        } catch (Exception exception) {
            throw new IllegalStateException("Não foi possível registrar a resposta da compra", exception);
        }
    }

    private Instant micros(Instant value) { return value.truncatedTo(ChronoUnit.MICROS); }
    private OffsetDateTime timestamp(Instant value) { return value.atOffset(ZoneOffset.UTC); }

    private record PendingIdentity(UUID establishmentId, String key) { }
    private record PendingPurchase(UUID id, UUID establishmentId, UUID creatorId, UUID walletId, long amount,
            String key, String hash, Instant createdAt, Instant expiresAt, int attempts, String state) { }
}

sealed interface ConfirmationResult {
    record Confirmed(String body) implements ConfirmationResult { }
    record NotFound() implements ConfirmationResult { }
    record Forbidden() implements ConfirmationResult { }
    record Expired() implements ConfirmationResult { }
    record Exhausted() implements ConfirmationResult { }
    record WrongCode() implements ConfirmationResult { }
    record Insufficient() implements ConfirmationResult { }
}
