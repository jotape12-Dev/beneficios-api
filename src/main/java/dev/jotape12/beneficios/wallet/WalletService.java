package dev.jotape12.beneficios.wallet;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.springframework.dao.DataAccessException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class WalletService {
    private static final int MAX_PAGE_SIZE = 100;

    private final JdbcTemplate jdbc;
    private final String lockTimeout;

    public WalletService(JdbcTemplate jdbc, @Value("${app.wallet.lock-timeout:5s}") String lockTimeout) {
        this.jdbc = jdbc;
        this.lockTimeout = lockTimeout;
    }

    @Transactional
    public CreditReceipt credit(UUID walletId, long amount) {
        if (amount <= 0) {
            throw new InvalidCreditAmountException();
        }
        jdbc.query("SELECT set_config('lock_timeout', ?, true)", result -> { result.next(); return null; }, lockTimeout);
        List<UUID> lockedWallets;
        try {
            lockedWallets = jdbc.query("SELECT id FROM carteira WHERE id = ? FOR UPDATE",
                    (result, row) -> result.getObject("id", UUID.class), walletId);
        } catch (DataAccessException exception) {
            if (isPostgresLockTimeout(exception)) {
                throw new WalletLockTimeoutException();
            }
            throw exception;
        }
        if (lockedWallets.isEmpty()) {
            throw new WalletNotFoundException();
        }
        Long ledgerId = jdbc.queryForObject("INSERT INTO lancamento "
                        + "(carteira_id, tipo, valor_centavos) VALUES (?, 'CREDITO', ?) RETURNING id",
                Long.class, walletId, amount);
        return new CreditReceipt(ledgerId, walletId, amount);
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
                        + "l.estabelecimento_id, l.criado_em FROM lancamento l "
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
                result.getObject("estabelecimento_id", UUID.class), createdAt.toInstant());
    }

    private boolean isPostgresLockTimeout(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLException sqlException && "55P03".equals(sqlException.getSQLState())) {
                return true;
            }
        }
        return false;
    }
}
