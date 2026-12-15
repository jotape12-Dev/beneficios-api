package dev.jotape12.beneficios.purchase;

import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Service;

/** Fachada não transacional: resultados persistidos viram erros somente após o commit (D1). */
@Service
public class PendingPurchaseService {
    private final PendingPurchaseTransactionService transactions;

    public PendingPurchaseService(PendingPurchaseTransactionService transactions) {
        this.transactions = transactions;
    }

    public PurchaseResponse confirm(UUID establishmentId, UUID pendingId, String code) {
        ConfirmationResult result = transactions.confirm(establishmentId, pendingId, code);
        if (result instanceof ConfirmationResult.Confirmed confirmed) return new PurchaseResponse(201, confirmed.body());
        if (result instanceof ConfirmationResult.NotFound) throw new ConfirmationNotFoundException();
        if (result instanceof ConfirmationResult.Forbidden) throw new ConfirmationForbiddenException();
        if (result instanceof ConfirmationResult.Expired) throw new ConfirmationExpiredException();
        if (result instanceof ConfirmationResult.Exhausted) throw new ConfirmationExhaustedException();
        if (result instanceof ConfirmationResult.WrongCode) throw new ConfirmationCodeInvalidException();
        if (result instanceof ConfirmationResult.Insufficient) throw new ConfirmationInsufficientBalanceException();
        throw new IllegalStateException("Resultado de confirmação desconhecido");
    }

    public List<ConfirmationView> listForCollaborator(UUID collaboratorId) {
        return transactions.listForCollaborator(collaboratorId);
    }
}
