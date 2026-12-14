package dev.jotape12.beneficios.purchase;

import java.util.UUID;
import org.postgresql.util.PSQLException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;

@Service
public class ReversalService {
    private static final String REVERSAL_INDEX = "uq_lancamento_estornado_id";

    private final ReversalTransactionService transactionService;

    public ReversalService(ReversalTransactionService transactionService) {
        this.transactionService = transactionService;
    }

    public ReversalResponse reverse(UUID establishmentId, long purchaseId) {
        try {
            return transactionService.reverse(establishmentId, purchaseId);
        } catch (DataIntegrityViolationException exception) {
            if (isReversalIndexViolation(exception)) throw new ReversalConflictException();
            throw exception;
        }
    }

    private boolean isReversalIndexViolation(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof PSQLException sqlException
                    && "23505".equals(sqlException.getSQLState())
                    && sqlException.getServerErrorMessage() != null
                    && REVERSAL_INDEX.equals(sqlException.getServerErrorMessage().getConstraint())) {
                return true;
            }
        }
        return false;
    }
}
