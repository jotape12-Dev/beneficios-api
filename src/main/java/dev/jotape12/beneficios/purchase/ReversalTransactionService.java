package dev.jotape12.beneficios.purchase;

import dev.jotape12.beneficios.attempt.AttemptEventType;
import dev.jotape12.beneficios.attempt.AttemptRecorder;
import dev.jotape12.beneficios.attempt.AttemptStatus;
import dev.jotape12.beneficios.wallet.BalanceLimit;
import dev.jotape12.beneficios.wallet.PostgresLockTimeouts;
import dev.jotape12.beneficios.wallet.WalletLockTimeoutException;
import dev.jotape12.beneficios.wallet.WalletNotFoundException;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

@Service
public class ReversalTransactionService {
    private final JdbcTemplate jdbc;
    private final JsonMapper jsonMapper;
    private final String lockTimeout;
    private final AttemptRecorder attempts;
    private final Clock clock;

    public ReversalTransactionService(JdbcTemplate jdbc, JsonMapper jsonMapper, AttemptRecorder attempts, Clock clock,
            @Value("${app.wallet.lock-timeout:5s}") String lockTimeout) {
        this.jdbc = jdbc;
        this.jsonMapper = jsonMapper;
        this.attempts = attempts;
        this.clock = clock;
        this.lockTimeout = lockTimeout;
    }

    @Transactional
    public ReversalResponse reverse(UUID establishmentId, long purchaseId) {
        List<PurchaseForReversal> purchases = jdbc.query("SELECT id, carteira_id, estabelecimento_id, tipo, valor_centavos "
                        + "FROM lancamento WHERE id = ?",
                (result, row) -> new PurchaseForReversal(result.getLong("id"),
                        result.getObject("carteira_id", UUID.class),
                        result.getObject("estabelecimento_id", UUID.class),
                        result.getString("tipo"), result.getLong("valor_centavos")), purchaseId);
        if (purchases.isEmpty()) throw new ReversalNotFoundException();

        PurchaseForReversal purchase = purchases.get(0);
        if (!"DEBITO".equals(purchase.tipo())) throw new ReversalInvalidTypeException();
        if (!establishmentId.equals(purchase.estabelecimentoId())) throw new ReversalForbiddenException();

        PostgresLockTimeouts.configureLocalTimeout(jdbc, lockTimeout);
        try {
            List<UUID> lockedWallets = jdbc.query("SELECT id FROM carteira WHERE id = ? FOR UPDATE",
                    (result, row) -> result.getObject("id", UUID.class), purchase.carteiraId());
            if (lockedWallets.isEmpty()) throw new WalletNotFoundException();
        } catch (DataAccessException exception) {
            if (PostgresLockTimeouts.causedByLockTimeout(exception)) throw new WalletLockTimeoutException();
            throw exception;
        }

        List<Long> existingReversals = jdbc.query("SELECT id FROM lancamento WHERE lancamento_estornado_id = ?",
                (result, row) -> result.getLong("id"), purchaseId);
        if (!existingReversals.isEmpty()) throw new ReversalConflictException();
        BalanceLimit.requireRoomFor(jdbc, purchase.carteiraId(), purchase.valorCentavos());

        ReversalReceipt receipt = jdbc.queryForObject("INSERT INTO lancamento "
                        + "(carteira_id, estabelecimento_id, tipo, valor_centavos, lancamento_estornado_id) "
                        + "VALUES (?, ?, 'ESTORNO', ?, ?) RETURNING id, criado_em",
                (result, row) -> new ReversalReceipt(result.getLong("id"), purchaseId, purchase.valorCentavos(),
                        result.getObject("criado_em", OffsetDateTime.class).toInstant()),
                purchase.carteiraId(), purchase.estabelecimentoId(), purchase.valorCentavos(), purchaseId);
        // Estrito, na mesma transação do ESTORNO. Débitos anteriores à V9 não têm tentativa: nada a reconstruir.
        attempts.attemptForLedgerEntry(purchaseId).ifPresent(attemptId -> attempts.appendEvent(attemptId,
                AttemptEventType.REVERSED, AttemptStatus.REVERSED, null, null, AttemptStatus.REVERSED, null, null,
                receipt.estornoId(), clock.instant()));
        String body;
        try {
            body = jsonMapper.writeValueAsString(receipt);
        } catch (Exception exception) {
            throw new IllegalStateException("Não foi possível registrar a resposta do estorno", exception);
        }
        return new ReversalResponse(201, body);
    }

    private record PurchaseForReversal(long id, UUID carteiraId, UUID estabelecimentoId,
            String tipo, long valorCentavos) { }
}
