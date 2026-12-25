package dev.jotape12.beneficios.wallet;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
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
public class WalletService {
    private static final int MAX_PAGE_SIZE = 100;
    private static final int MAX_KEY_LENGTH = 128;

    private final JdbcTemplate jdbc;
    private final JsonMapper jsonMapper;
    private final String lockTimeout;
    private final CreditLimits creditLimits;

    public WalletService(JdbcTemplate jdbc, JsonMapper jsonMapper,
            @Value("${app.wallet.lock-timeout:5s}") String lockTimeout, CreditLimits creditLimits) {
        this.jdbc = jdbc;
        this.jsonMapper = jsonMapper;
        this.lockTimeout = lockTimeout;
        this.creditLimits = creditLimits;
    }

    /**
     * Uma chave por usuário de RH credita no máximo uma vez. A repetição devolve a resposta gravada antes de olhar
     * carteira, tetos ou saldo. Recusa não grava nada: a mesma chave pode ser reenviada depois.
     */
    @Transactional
    public CreditResponse credit(UUID hrId, String key, UUID walletId, long amount) {
        if (key == null || key.isBlank() || key.length() > MAX_KEY_LENGTH) {
            throw new InvalidIdempotencyKeyException();
        }
        if (amount <= 0) {
            throw new InvalidCreditAmountException();
        }
        String requestHash = HexFormat.of().formatHex(sha256("carteiraId=" + walletId + "|valorCentavos=" + amount));
        PostgresLockTimeouts.configureLocalTimeout(jdbc, lockTimeout);
        lockKey(hrId, key);
        List<CreditResponse> completed = jdbc.query("SELECT hash_sha256, status_code, response_body "
                        + "FROM credito_idempotencia WHERE rh_id = ? AND idempotency_key = ?",
                (result, row) -> {
                    if (!requestHash.equals(result.getString("hash_sha256"))) {
                        throw new CreditConflictException();
                    }
                    return new CreditResponse(result.getInt("status_code"), result.getString("response_body"));
                }, hrId, key);
        if (!completed.isEmpty()) {
            return completed.get(0);
        }
        List<UUID> lockedWallets;
        try {
            lockedWallets = jdbc.query("SELECT id FROM carteira WHERE id = ? FOR UPDATE",
                    (result, row) -> result.getObject("id", UUID.class), walletId);
        } catch (DataAccessException exception) {
            if (PostgresLockTimeouts.causedByLockTimeout(exception)) {
                throw new WalletLockTimeoutException();
            }
            throw exception;
        }
        if (lockedWallets.isEmpty()) {
            throw new WalletNotFoundException();
        }
        creditLimits.checkAmount(amount);
        creditLimits.checkBalance(BalanceLimit.requireRoomFor(jdbc, walletId, amount), amount);
        Long ledgerId = jdbc.queryForObject("INSERT INTO lancamento "
                        + "(carteira_id, tipo, valor_centavos) VALUES (?, 'CREDITO', ?) RETURNING id",
                Long.class, walletId, amount);
        String body = jsonMapper.writeValueAsString(new CreditReceipt(ledgerId, walletId, amount));
        jdbc.update("INSERT INTO credito_idempotencia "
                        + "(rh_id, idempotency_key, hash_sha256, status_code, response_body, lancamento_id) "
                        + "VALUES (?, ?, ?, 201, ?, ?)", hrId, key, requestHash, body, ledgerId);
        return new CreditResponse(201, body);
    }

    /** Põe em fila as requisições simultâneas com a mesma chave; a trava vale até o fim da transação. */
    private void lockKey(UUID hrId, String key) {
        long lock = ByteBuffer.wrap(sha256("credito|" + hrId + "|" + key)).getLong();
        try {
            jdbc.query("SELECT pg_advisory_xact_lock(?)", result -> { result.next(); return null; }, lock);
        } catch (DataAccessException exception) {
            if (PostgresLockTimeouts.causedByLockTimeout(exception)) {
                throw new WalletLockTimeoutException();
            }
            throw exception;
        }
    }

    private byte[] sha256(String value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 indisponível", exception);
        }
    }

    @Transactional(readOnly = true)
    public List<WalletBalance> balances(UUID ownerId) {
        return jdbc.query("SELECT c.id AS carteira_id, c.categoria, "
                        + "COALESCE(SUM(CASE WHEN l.tipo IN ('CREDITO', 'ESTORNO') THEN l.valor_centavos "
                        + "WHEN l.tipo = 'DEBITO' THEN -l.valor_centavos ELSE 0 END), 0) AS saldo "
                        + "FROM carteira c LEFT JOIN lancamento l ON l.carteira_id = c.id "
                        + "WHERE c.colaborador_id = ? GROUP BY c.id, c.categoria "
                        + "ORDER BY c.categoria, c.id",
                (result, row) -> new WalletBalance(result.getObject("carteira_id", UUID.class),
                        result.getString("categoria"), BalanceAmounts.exactLong(result.getBigDecimal("saldo"))),
                ownerId);
    }

    @Transactional(readOnly = true)
    public StatementPage statement(UUID ownerId, int page, int size) {
        if (page < 0 || size < 1 || size > MAX_PAGE_SIZE) {
            throw new InvalidPageRequestException();
        }
        long offset = Math.multiplyExact((long) page, size);
        Long total = jdbc.queryForObject("SELECT COUNT(*) FROM lancamento l "
                + "JOIN carteira c ON c.id = l.carteira_id WHERE c.colaborador_id = ?", Long.class, ownerId);
        List<LedgerEntry> entries = jdbc.query("SELECT l.id, l.carteira_id, l.tipo, l.valor_centavos, "
                        + "l.estabelecimento_id, l.lancamento_estornado_id, l.criado_em FROM lancamento l "
                        + "JOIN carteira c ON c.id = l.carteira_id WHERE c.colaborador_id = ? "
                        + "ORDER BY l.criado_em DESC, l.id DESC LIMIT ? OFFSET ?",
                (result, row) -> mapLedgerEntry(result), ownerId, size, offset);
        int totalPages = total == 0 ? 0 : (int) ((total + size - 1) / size);
        return new StatementPage(entries, page, size, total, totalPages);
    }

    private LedgerEntry mapLedgerEntry(ResultSet result) throws SQLException {
        OffsetDateTime createdAt = result.getObject("criado_em", OffsetDateTime.class);
        return new LedgerEntry(result.getLong("id"), result.getObject("carteira_id", UUID.class),
                result.getString("tipo"), result.getLong("valor_centavos"),
                result.getObject("estabelecimento_id", UUID.class), result.getObject("lancamento_estornado_id", Long.class),
                createdAt.toInstant());
    }
}
