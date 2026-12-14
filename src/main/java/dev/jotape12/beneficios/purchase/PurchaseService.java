package dev.jotape12.beneficios.purchase;

import dev.jotape12.beneficios.wallet.WalletLockTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

@Service
public class PurchaseService {
    private final JdbcTemplate jdbc;
    private final JsonMapper jsonMapper;
    private final String lockTimeout;

    public PurchaseService(JdbcTemplate jdbc, JsonMapper jsonMapper,
            @Value("${app.wallet.lock-timeout:5s}") String lockTimeout) {
        this.jdbc = jdbc;
        this.jsonMapper = jsonMapper;
        this.lockTimeout = lockTimeout;
    }

    @Transactional
    public PurchaseResponse purchase(UUID establishmentId, String key, PurchaseRequest request) {
        if (key == null || key.isBlank() || key.length() > 128) {
            throw new InvalidIdempotencyKeyException();
        }
        String requestHash = fingerprint(request);
        jdbc.query("SELECT set_config('lock_timeout', ?, true)", result -> { result.next(); return null; }, lockTimeout);
        try {
            jdbc.query("SELECT pg_advisory_xact_lock(?)", result -> { result.next(); return null; },
                    advisoryKey(establishmentId, key));
        } catch (DataAccessException exception) {
            if (isPostgresLockTimeout(exception)) throw new WalletLockTimeoutException();
            throw exception;
        }

        List<PurchaseResponse> existing = jdbc.query("SELECT hash_sha256, status_code, response_body "
                        + "FROM compra_idempotencia WHERE estabelecimento_id = ? AND idempotency_key = ?",
                (result, row) -> {
                    String savedHash = result.getString("hash_sha256");
                    if (!MessageDigest.isEqual(savedHash.getBytes(StandardCharsets.US_ASCII),
                            requestHash.getBytes(StandardCharsets.US_ASCII))) {
                        throw new PurchaseConflictException();
                    }
                    return new PurchaseResponse(result.getInt("status_code"), result.getString("response_body"));
                }, establishmentId, key);
        if (!existing.isEmpty()) return existing.get(0);

        String establishmentCategory = jdbc.query("SELECT categoria FROM estabelecimento WHERE id = ?",
                result -> result.next() ? result.getString("categoria") : null, establishmentId);
        if (establishmentCategory == null) throw new EstablishmentNotFoundException();

        try {
            List<UUID> wallet = jdbc.query("SELECT id FROM carteira WHERE id = ? FOR UPDATE",
                    (result, row) -> result.getObject("id", UUID.class), request.carteiraId());
            if (wallet.isEmpty()) throw new dev.jotape12.beneficios.wallet.WalletNotFoundException();
        } catch (DataAccessException exception) {
            if (isPostgresLockTimeout(exception)) throw new WalletLockTimeoutException();
            throw exception;
        }

        String walletCategory = jdbc.queryForObject("SELECT categoria FROM carteira WHERE id = ?", String.class,
                request.carteiraId());
        if (!establishmentCategory.equals(walletCategory)) throw new PurchaseRejectedException();
        long balance = jdbc.queryForObject("SELECT COALESCE(SUM(CASE WHEN tipo IN ('CREDITO','ESTORNO') "
                        + "THEN valor_centavos WHEN tipo='DEBITO' THEN -valor_centavos ELSE 0 END),0) "
                        + "FROM lancamento WHERE carteira_id = ?", Long.class, request.carteiraId());
        if (request.valorCentavos() > balance) throw new PurchaseRejectedException();

        var inserted = jdbc.queryForObject("INSERT INTO lancamento "
                        + "(carteira_id, estabelecimento_id, tipo, valor_centavos) "
                        + "VALUES (?, ?, 'DEBITO', ?) RETURNING id, criado_em",
                (result, row) -> new PurchaseReceipt(result.getLong("id"), request.carteiraId(),
                        request.valorCentavos(), result.getObject("criado_em", OffsetDateTime.class).toInstant()),
                request.carteiraId(), establishmentId, request.valorCentavos());
        String body;
        try {
            body = jsonMapper.writeValueAsString(inserted);
        } catch (Exception exception) {
            throw new IllegalStateException("Não foi possível registrar a resposta da compra", exception);
        }
        jdbc.update("INSERT INTO compra_idempotencia "
                        + "(estabelecimento_id, idempotency_key, hash_sha256, status_code, response_body, lancamento_id) "
                        + "VALUES (?, ?, ?, 201, ?, ?)",
                establishmentId, key, requestHash, body, inserted.lancamentoId());
        return new PurchaseResponse(201, body);
    }

    private long advisoryKey(UUID establishmentId, String key) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest((establishmentId + "|" + key).getBytes(StandardCharsets.UTF_8));
            return ByteBuffer.wrap(digest, 0, Long.BYTES).getLong();
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 indisponível", exception);
        }
    }

    private String fingerprint(PurchaseRequest request) {
        String canonical = "carteiraId=" + request.carteiraId() + "|valorCentavos=" + request.valorCentavos();
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 indisponível", exception);
        }
    }

    private boolean isPostgresLockTimeout(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLException sqlException && "55P03".equals(sqlException.getSQLState())) return true;
        }
        return false;
    }
}
