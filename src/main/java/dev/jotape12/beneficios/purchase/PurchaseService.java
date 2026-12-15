package dev.jotape12.beneficios.purchase;

import java.util.UUID;
import org.springframework.stereotype.Service;

/** Não transacional: a implementação de compra confirma o retorno antes de expor uma resposta HTTP. */
@Service
public class PurchaseService {
    private final PurchaseTransactionService transactions;

    public PurchaseService(PurchaseTransactionService transactions) { this.transactions = transactions; }

    public PurchaseResponse purchase(UUID establishmentId, String key, PurchaseRequest request) {
        return transactions.purchase(establishmentId, key, request);
    }
}
