package dev.jotape12.beneficios.purchase;

import dev.jotape12.beneficios.attempt.AttemptReason;
import java.util.UUID;
import org.springframework.stereotype.Service;

/**
 * Não transacional: a implementação de compra confirma o retorno antes de expor uma resposta HTTP.
 * Recusas são traduzidas DEPOIS do commit, com exatamente o mesmo erro HTTP de antes da V9
 * (422 único para categoria/saldo; 409 para cota de pendências).
 */
@Service
public class PurchaseService {
    private final PurchaseTransactionService transactions;

    public PurchaseService(PurchaseTransactionService transactions) { this.transactions = transactions; }

    public PurchaseResponse purchase(UUID establishmentId, String key, PurchaseRequest request) {
        PurchaseOutcome outcome = transactions.purchase(establishmentId, key, request);
        if (outcome instanceof PurchaseOutcome.Completed completed) return completed.response();
        PurchaseOutcome.Declined declined = (PurchaseOutcome.Declined) outcome;
        if (declined.reason() == AttemptReason.PENDING_LIMIT_REACHED) throw new PendingQuotaExceededException();
        throw new PurchaseRejectedException();
    }
}
