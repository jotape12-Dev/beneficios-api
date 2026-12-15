package dev.jotape12.beneficios.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import dev.jotape12.beneficios.purchase.ReversalConflictException;
import dev.jotape12.beneficios.purchase.ReversalController;
import dev.jotape12.beneficios.purchase.ReversalService;
import dev.jotape12.beneficios.purchase.ReversalTransactionService;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.postgresql.util.PSQLException;
import org.postgresql.util.ServerErrorMessage;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.security.oauth2.jwt.Jwt;

class ReversalServiceTest {
    @Test
    void mapsUniqueReversalIndexViolationToConflictOutsideTheTransaction() {
        UUID establishmentId = UUID.randomUUID();
        long purchaseId = 42L;
        ReversalTransactionService transactionService = mock(ReversalTransactionService.class);
        ServerErrorMessage serverError = mock(ServerErrorMessage.class);
        PSQLException postgresException = mock(PSQLException.class);
        when(serverError.getConstraint()).thenReturn("uq_lancamento_estornado_id");
        when(postgresException.getSQLState()).thenReturn("23505");
        when(postgresException.getServerErrorMessage()).thenReturn(serverError);
        when(transactionService.reverse(establishmentId, purchaseId))
                .thenThrow(new DataIntegrityViolationException("unique reversal index", postgresException));
        ReversalService service = new ReversalService(transactionService);

        ReversalController controller = new ReversalController(service);
        Jwt jwt = Jwt.withTokenValue("test-token").header("alg", "HS256")
                .claim("uid", establishmentId.toString()).build();
        assertThatThrownBy(() -> controller.reverse(jwt, purchaseId))
                .isInstanceOfSatisfying(ReversalConflictException.class, conflict -> {
                    var response = new ApiExceptionHandler().handleReversalConflict(conflict);
                    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
                    assertThat(response.getBody().getDetail()).isEqualTo("Compra já estornada");
                });
    }

    @Test
    void propagatesDataIntegrityViolationWhenUniqueConstraintDiffers() {
        UUID establishmentId = UUID.randomUUID();
        long purchaseId = 42L;
        ReversalTransactionService transactionService = mock(ReversalTransactionService.class);
        ServerErrorMessage serverError = mock(ServerErrorMessage.class);
        PSQLException postgresException = mock(PSQLException.class);
        when(serverError.getConstraint()).thenReturn("other_unique_constraint");
        when(postgresException.getSQLState()).thenReturn("23505");
        when(postgresException.getServerErrorMessage()).thenReturn(serverError);
        DataIntegrityViolationException violation = new DataIntegrityViolationException("other constraint", postgresException);
        when(transactionService.reverse(establishmentId, purchaseId)).thenThrow(violation);
        ReversalService service = new ReversalService(transactionService);

        assertThatThrownBy(() -> service.reverse(establishmentId, purchaseId))
                .isSameAs(violation);
    }

    @Test
    void propagatesDataIntegrityViolationForForeignKeyError23503() {
        UUID establishmentId = UUID.randomUUID();
        long purchaseId = 42L;
        ReversalTransactionService transactionService = mock(ReversalTransactionService.class);
        ServerErrorMessage serverError = mock(ServerErrorMessage.class);
        PSQLException postgresException = mock(PSQLException.class);
        when(serverError.getConstraint()).thenReturn("uq_lancamento_estornado_id");
        when(postgresException.getSQLState()).thenReturn("23503");
        when(postgresException.getServerErrorMessage()).thenReturn(serverError);
        DataIntegrityViolationException violation = new DataIntegrityViolationException("fk violation", postgresException);
        when(transactionService.reverse(establishmentId, purchaseId)).thenThrow(violation);
        ReversalService service = new ReversalService(transactionService);

        assertThatThrownBy(() -> service.reverse(establishmentId, purchaseId))
                .isSameAs(violation);
    }
}
