package dev.jotape12.beneficios.purchase;

import dev.jotape12.beneficios.attempt.AttemptEventType;
import dev.jotape12.beneficios.attempt.AttemptReason;
import dev.jotape12.beneficios.attempt.AttemptRecorder;
import dev.jotape12.beneficios.attempt.AttemptStatus;
import dev.jotape12.beneficios.wallet.BalanceAmounts;
import dev.jotape12.beneficios.wallet.InvalidIdempotencyKeyException;
import dev.jotape12.beneficios.wallet.PostgresLockTimeouts;
import dev.jotape12.beneficios.wallet.WalletLockTimeoutException;
import dev.jotape12.beneficios.wallet.WalletNotFoundException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

@Service
public class PurchaseTransactionService {
    private final JdbcTemplate jdbc;
    private final JsonMapper jsonMapper;
    private final Clock clock;
    private final String lockTimeout;
    private final long otpLimit;
    private final Duration otpTtl;
    private final AttemptRecorder attempts;

    public PurchaseTransactionService(JdbcTemplate jdbc, JsonMapper jsonMapper, Clock clock, AttemptRecorder attempts,
            @Value("${app.wallet.lock-timeout:5s}") String lockTimeout,
            @Value("${app.compra.otp-limite-centavos:20000}") long otpLimit,
            @Value("${app.compra.otp-ttl:PT5M}") Duration otpTtl) {
        this.jdbc = jdbc;
        this.jsonMapper = jsonMapper;
        this.clock = clock;
        this.lockTimeout = lockTimeout;
        this.otpLimit = otpLimit;
        this.otpTtl = otpTtl;
        this.attempts = attempts;
        if (otpLimit < 1 || otpTtl.isNegative() || otpTtl.isZero()) {
            throw new IllegalStateException("app.compra.otp-limite-centavos e app.compra.otp-ttl devem ser positivos");
        }
    }

    /**
     * Recusas previstas (categoria, saldo, cota de pendências) NÃO lançam exceção aqui: viram
     * {@link PurchaseOutcome.Declined}, a evidência é confirmada SEM débito e a fachada traduz para HTTP
     * depois do commit (padrão D1). Replays 201/202 retornam antes de qualquer decisão e não geram evento.
     */
    @Transactional
    public PurchaseOutcome purchase(UUID establishmentId, String key, PurchaseRequest request) {
        if (key == null || key.isBlank() || key.length() > 128) throw new InvalidIdempotencyKeyException();
        String requestHash = fingerprint(request);
        PostgresLockTimeouts.configureLocalTimeout(jdbc, lockTimeout);
        acquireAdvisory(establishmentId, key);

        List<PurchaseResponse> completed = jdbc.query("SELECT hash_sha256, status_code, response_body "
                        + "FROM compra_idempotencia WHERE estabelecimento_id = ? AND idempotency_key = ?",
                (result, row) -> {
                    if (!sameHash(result.getString("hash_sha256"), requestHash)) throw new PurchaseConflictException();
                    return new PurchaseResponse(result.getInt("status_code"), result.getString("response_body"));
                }, establishmentId, key);
        if (!completed.isEmpty()) return new PurchaseOutcome.Completed(completed.get(0));

        Instant replayNow = micros(clock.instant());
        List<PendingReplay> pending = jdbc.query("SELECT id, carteira_id, hash_sha256, estado, expira_em "
                        + "FROM compra_pendente WHERE estabelecimento_id = ? AND chave_idempotencia = ?",
                (result, row) -> new PendingReplay(result.getObject("id", UUID.class),
                        result.getObject("carteira_id", UUID.class), result.getString("hash_sha256"),
                        result.getString("estado"), result.getObject("expira_em", OffsetDateTime.class).toInstant()),
                establishmentId, key);
        if (!pending.isEmpty()) {
            PendingReplay previous = pending.get(0);
            if (!sameHash(previous.hash(), requestHash)) throw new PurchaseConflictException();
            if (!"PENDENTE".equals(previous.state()) || !previous.expiresAt().isAfter(replayNow)) {
                throw new PendingPurchaseConflictException();
            }
            return new PurchaseOutcome.Completed(pendingResponse(previous.id(), previous.expiresAt()));
        }

        String establishmentCategory = jdbc.query("SELECT categoria FROM estabelecimento WHERE id = ?",
                result -> result.next() ? result.getString("categoria") : null, establishmentId);
        if (establishmentCategory == null) throw new EstablishmentNotFoundException();

        List<LockedWallet> lockedWallets;
        try {
            lockedWallets = jdbc.query("SELECT categoria, colaborador_id FROM carteira WHERE id = ? FOR UPDATE",
                    (result, row) -> new LockedWallet(result.getString("categoria"),
                            result.getObject("colaborador_id", UUID.class)), request.carteiraId());
        } catch (DataAccessException exception) {
            if (PostgresLockTimeouts.causedByLockTimeout(exception)) throw new WalletLockTimeoutException();
            throw exception;
        }
        if (lockedWallets.isEmpty()) throw new WalletNotFoundException();
        LockedWallet wallet = lockedWallets.get(0);
        Instant now = micros(clock.instant());
        Decision decision = new Decision(establishmentId, request, wallet, establishmentCategory, now);
        if (!establishmentCategory.equals(wallet.category())) {
            return decline(decision, AttemptReason.CATEGORY_MISMATCH, null);
        }

        BigDecimal balanceTotal = jdbc.queryForObject("SELECT COALESCE(SUM(CASE WHEN tipo IN ('CREDITO','ESTORNO') "
                        + "THEN valor_centavos WHEN tipo='DEBITO' THEN -valor_centavos ELSE 0 END),0) "
                        + "FROM lancamento WHERE carteira_id = ?", BigDecimal.class, request.carteiraId());
        long balance = BalanceAmounts.exactLong(balanceTotal);
        if (request.valorCentavos() > balance) return decline(decision, AttemptReason.INSUFFICIENT_FUNDS, balance);

        if (request.valorCentavos() >= otpLimit) {
            if (pendingQuotaExceeded(establishmentId, request, now)) {
                return decline(decision, AttemptReason.PENDING_LIMIT_REACHED, null);
            }
            UUID pendingId = createPending(establishmentId, request, key, requestHash, now);
            attempts.recordDecision(decision.attempt(AttemptStatus.PENDING_CONFIRMATION, null,
                    AttemptEventType.PENDING_CREATED, null, pendingId, null));
            return new PurchaseOutcome.Completed(pendingResponseForLastInsert(establishmentId, key));
        }

        PurchaseReceipt receipt = insertDebit(establishmentId, request);
        attempts.recordDecision(decision.attempt(AttemptStatus.APPROVED, null, AttemptEventType.DECIDED, null, null,
                receipt.lancamentoId()));
        String body = serialize(receipt);
        jdbc.update("INSERT INTO compra_idempotencia "
                        + "(estabelecimento_id, idempotency_key, hash_sha256, status_code, response_body, lancamento_id) "
                        + "VALUES (?, ?, ?, 201, ?, ?)",
                establishmentId, key, requestHash, body, receipt.lancamentoId());
        return new PurchaseOutcome.Completed(new PurchaseResponse(201, body));
    }

    /** Recusa: evidência em savepoint (melhor esforço) e nenhum efeito financeiro. */
    private PurchaseOutcome decline(Decision decision, AttemptReason reason, Long availableCents) {
        attempts.bestEffort("purchase-decline", () -> attempts.recordDecision(decision.attempt(AttemptStatus.DECLINED,
                reason, AttemptEventType.DECIDED, availableCents, null, null)));
        return new PurchaseOutcome.Declined(reason);
    }

    private boolean pendingQuotaExceeded(UUID establishmentId, PurchaseRequest request, Instant now) {
        Instant windowStart = now.minus(otpTtl);
        Integer walletCount = jdbc.queryForObject("SELECT COUNT(*) FROM compra_pendente "
                        + "WHERE carteira_id = ? AND estado <> 'CONFIRMADA' AND criado_em > ?",
                Integer.class, request.carteiraId(), timestamp(windowStart));
        Integer establishmentCount = jdbc.queryForObject("SELECT COUNT(*) FROM compra_pendente "
                        + "WHERE carteira_id = ? AND estabelecimento_id = ? AND estado <> 'CONFIRMADA' AND criado_em > ?",
                Integer.class, request.carteiraId(), establishmentId, timestamp(windowStart));
        return walletCount >= 5 || establishmentCount >= 2;
    }

    private UUID createPending(UUID establishmentId, PurchaseRequest request, String key, String requestHash, Instant now) {
        UUID pendingId = UUID.randomUUID();
        Instant expiresAt = now.plus(otpTtl);
        jdbc.update("INSERT INTO compra_pendente (id, estabelecimento_id, criado_por, carteira_id, valor_centavos, "
                        + "chave_idempotencia, hash_sha256, criado_em, expira_em, tentativas, estado) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 0, 'PENDENTE')",
                pendingId, establishmentId, establishmentId, request.carteiraId(), request.valorCentavos(), key,
                requestHash, timestamp(now), timestamp(expiresAt));
        return pendingId;
    }

    private PurchaseResponse pendingResponseForLastInsert(UUID establishmentId, String key) {
        PendingReplay pending = jdbc.queryForObject("SELECT id, expira_em FROM compra_pendente "
                        + "WHERE estabelecimento_id = ? AND chave_idempotencia = ?",
                (result, row) -> new PendingReplay(result.getObject("id", UUID.class), null, null, null,
                        result.getObject("expira_em", OffsetDateTime.class).toInstant()), establishmentId, key);
        return pendingResponse(pending.id(), pending.expiresAt());
    }

    private PurchaseResponse pendingResponse(UUID pendingId, Instant expiresAt) {
        return new PurchaseResponse(202, serialize(new PendingPurchaseReceipt(pendingId, expiresAt)));
    }

    private PurchaseReceipt insertDebit(UUID establishmentId, PurchaseRequest request) {
        return jdbc.queryForObject("INSERT INTO lancamento (carteira_id, estabelecimento_id, tipo, valor_centavos) "
                        + "VALUES (?, ?, 'DEBITO', ?) RETURNING id, criado_em",
                (result, row) -> new PurchaseReceipt(result.getLong("id"), request.carteiraId(),
                        request.valorCentavos(), result.getObject("criado_em", OffsetDateTime.class).toInstant()),
                request.carteiraId(), establishmentId, request.valorCentavos());
    }

    private String serialize(Object value) {
        try {
            return jsonMapper.writeValueAsString(value);
        } catch (Exception exception) {
            throw new IllegalStateException("Não foi possível registrar a resposta da compra", exception);
        }
    }

    private boolean sameHash(String persisted, String candidate) {
        return MessageDigest.isEqual(persisted.getBytes(StandardCharsets.US_ASCII), candidate.getBytes(StandardCharsets.US_ASCII));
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

    private String fingerprint(PurchaseRequest request) {
        String canonical = "carteiraId=" + request.carteiraId() + "|valorCentavos=" + request.valorCentavos();
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 indisponível", exception);
        }
    }

    private Instant micros(Instant value) { return value.truncatedTo(ChronoUnit.MICROS); }
    private OffsetDateTime timestamp(Instant value) { return value.atOffset(ZoneOffset.UTC); }

    private record LockedWallet(String category, UUID ownerId) { }

    private record Decision(UUID establishmentId, PurchaseRequest request, LockedWallet wallet,
            String acceptedCategory, Instant occurredAt) {
        AttemptRecorder.NewAttempt attempt(AttemptStatus status, AttemptReason reason, AttemptEventType type,
                Long availableCents, UUID pendingId, Long ledgerEntryId) {
            return new AttemptRecorder.NewAttempt(establishmentId, request.carteiraId(), wallet.ownerId(),
                    request.valorCentavos(), wallet.category(), acceptedCategory, status, reason, type,
                    availableCents, pendingId, ledgerEntryId, occurredAt);
        }
    }

    private record PendingReplay(UUID id, UUID walletId, String hash, String state, Instant expiresAt) { }
}
