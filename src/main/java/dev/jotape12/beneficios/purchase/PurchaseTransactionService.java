package dev.jotape12.beneficios.purchase;

import dev.jotape12.beneficios.wallet.BalanceAmounts;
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

    public PurchaseTransactionService(JdbcTemplate jdbc, JsonMapper jsonMapper, Clock clock,
            @Value("${app.wallet.lock-timeout:5s}") String lockTimeout,
            @Value("${app.compra.otp-limite-centavos:20000}") long otpLimit,
            @Value("${app.compra.otp-ttl:PT5M}") Duration otpTtl) {
        this.jdbc = jdbc;
        this.jsonMapper = jsonMapper;
        this.clock = clock;
        this.lockTimeout = lockTimeout;
        this.otpLimit = otpLimit;
        this.otpTtl = otpTtl;
        if (otpLimit < 1 || otpTtl.isNegative() || otpTtl.isZero()) {
            throw new IllegalStateException("app.compra.otp-limite-centavos e app.compra.otp-ttl devem ser positivos");
        }
    }

    @Transactional
    public PurchaseResponse purchase(UUID establishmentId, String key, PurchaseRequest request) {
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
        if (!completed.isEmpty()) return completed.get(0);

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
            return pendingResponse(previous.id(), previous.expiresAt());
        }

        String establishmentCategory = jdbc.query("SELECT categoria FROM estabelecimento WHERE id = ?",
                result -> result.next() ? result.getString("categoria") : null, establishmentId);
        if (establishmentCategory == null) throw new EstablishmentNotFoundException();

        List<String> walletCategories;
        try {
            walletCategories = jdbc.query("SELECT categoria FROM carteira WHERE id = ? FOR UPDATE",
                    (result, row) -> result.getString("categoria"), request.carteiraId());
        } catch (DataAccessException exception) {
            if (PostgresLockTimeouts.causedByLockTimeout(exception)) throw new WalletLockTimeoutException();
            throw exception;
        }
        if (walletCategories.isEmpty()) throw new WalletNotFoundException();
        if (!establishmentCategory.equals(walletCategories.get(0))) throw new PurchaseRejectedException();

        Instant now = micros(clock.instant());
        BigDecimal balanceTotal = jdbc.queryForObject("SELECT COALESCE(SUM(CASE WHEN tipo IN ('CREDITO','ESTORNO') "
                        + "THEN valor_centavos WHEN tipo='DEBITO' THEN -valor_centavos ELSE 0 END),0) "
                        + "FROM lancamento WHERE carteira_id = ?", BigDecimal.class, request.carteiraId());
        long balance = BalanceAmounts.exactLong(balanceTotal);
        if (request.valorCentavos() > balance) throw new PurchaseRejectedException();

        if (request.valorCentavos() >= otpLimit) {
            createPending(establishmentId, request, key, requestHash, now);
            return pendingResponseForLastInsert(establishmentId, key);
        }

        PurchaseReceipt receipt = insertDebit(establishmentId, request);
        String body = serialize(receipt);
        jdbc.update("INSERT INTO compra_idempotencia "
                        + "(estabelecimento_id, idempotency_key, hash_sha256, status_code, response_body, lancamento_id) "
                        + "VALUES (?, ?, ?, 201, ?, ?)",
                establishmentId, key, requestHash, body, receipt.lancamentoId());
        return new PurchaseResponse(201, body);
    }

    private void createPending(UUID establishmentId, PurchaseRequest request, String key, String requestHash, Instant now) {
        Instant windowStart = now.minus(otpTtl);
        Integer walletCount = jdbc.queryForObject("SELECT COUNT(*) FROM compra_pendente "
                        + "WHERE carteira_id = ? AND estado <> 'CONFIRMADA' AND criado_em > ?",
                Integer.class, request.carteiraId(), timestamp(windowStart));
        Integer establishmentCount = jdbc.queryForObject("SELECT COUNT(*) FROM compra_pendente "
                        + "WHERE carteira_id = ? AND estabelecimento_id = ? AND estado <> 'CONFIRMADA' AND criado_em > ?",
                Integer.class, request.carteiraId(), establishmentId, timestamp(windowStart));
        if (walletCount >= 5 || establishmentCount >= 2) throw new PendingQuotaExceededException();

        UUID pendingId = UUID.randomUUID();
        Instant expiresAt = now.plus(otpTtl);
        jdbc.update("INSERT INTO compra_pendente (id, estabelecimento_id, criado_por, carteira_id, valor_centavos, "
                        + "chave_idempotencia, hash_sha256, criado_em, expira_em, tentativas, estado) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 0, 'PENDENTE')",
                pendingId, establishmentId, establishmentId, request.carteiraId(), request.valorCentavos(), key,
                requestHash, timestamp(now), timestamp(expiresAt));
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

    private record PendingReplay(UUID id, UUID walletId, String hash, String state, Instant expiresAt) { }
}
