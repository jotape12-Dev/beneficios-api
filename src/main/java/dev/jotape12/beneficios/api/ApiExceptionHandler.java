package dev.jotape12.beneficios.api;

import dev.jotape12.beneficios.attempt.AttemptEvidenceUnavailableException;
import dev.jotape12.beneficios.attempt.AttemptNotFoundException;
import dev.jotape12.beneficios.attempt.InvalidAttemptQueryException;
import dev.jotape12.beneficios.auth.InvalidCredentialsException;
import dev.jotape12.beneficios.auth.InvalidRefreshTokenException;
import dev.jotape12.beneficios.operation.InvalidOperationDayException;
import dev.jotape12.beneficios.purchase.EstablishmentNotFoundException;
import dev.jotape12.beneficios.purchase.ConfirmationCodeInvalidException;
import dev.jotape12.beneficios.purchase.ConfirmationExpiredException;
import dev.jotape12.beneficios.purchase.ConfirmationExhaustedException;
import dev.jotape12.beneficios.purchase.ConfirmationForbiddenException;
import dev.jotape12.beneficios.purchase.ConfirmationInsufficientBalanceException;
import dev.jotape12.beneficios.purchase.ConfirmationNotFoundException;
import dev.jotape12.beneficios.purchase.PurchaseConflictException;
import dev.jotape12.beneficios.purchase.PendingPurchaseConflictException;
import dev.jotape12.beneficios.purchase.PendingQuotaExceededException;
import dev.jotape12.beneficios.purchase.PurchaseRejectedException;
import dev.jotape12.beneficios.purchase.ReversalConflictException;
import dev.jotape12.beneficios.purchase.ReversalForbiddenException;
import dev.jotape12.beneficios.purchase.ReversalInvalidTypeException;
import dev.jotape12.beneficios.purchase.ReversalNotFoundException;
import dev.jotape12.beneficios.wallet.BalanceLimitExceededException;
import dev.jotape12.beneficios.wallet.CreditConflictException;
import dev.jotape12.beneficios.wallet.CreditLimitExceededException;
import dev.jotape12.beneficios.wallet.InvalidCreditAmountException;
import dev.jotape12.beneficios.wallet.InvalidIdempotencyKeyException;
import dev.jotape12.beneficios.wallet.InvalidPageRequestException;
import dev.jotape12.beneficios.wallet.WalletLockTimeoutException;
import dev.jotape12.beneficios.wallet.WalletNotFoundException;
import java.nio.charset.StandardCharsets;
import java.util.stream.Collectors;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

@RestControllerAdvice
public class ApiExceptionHandler extends ResponseEntityExceptionHandler {
    @ExceptionHandler(InvalidCredentialsException.class)
    ResponseEntity<ProblemDetail> handleInvalidCredentials(InvalidCredentialsException exception) {
        return problem(HttpStatus.UNAUTHORIZED, exception.getMessage());
    }

    @ExceptionHandler(InvalidRefreshTokenException.class)
    ResponseEntity<ProblemDetail> handleInvalidRefreshToken(InvalidRefreshTokenException exception) {
        return problem(HttpStatus.UNAUTHORIZED, exception.getMessage());
    }

    @ExceptionHandler(WalletNotFoundException.class)
    ResponseEntity<ProblemDetail> handleWalletNotFound(WalletNotFoundException exception) {
        return problem(HttpStatus.NOT_FOUND, "Carteira não encontrada");
    }

    @ExceptionHandler(EstablishmentNotFoundException.class)
    ResponseEntity<ProblemDetail> handleEstablishmentNotFound(EstablishmentNotFoundException exception) {
        return problem(HttpStatus.NOT_FOUND, "Estabelecimento não encontrado");
    }

    @ExceptionHandler(InvalidIdempotencyKeyException.class)
    ResponseEntity<ProblemDetail> handleInvalidIdempotencyKey(InvalidIdempotencyKeyException exception) {
        return problem(HttpStatus.BAD_REQUEST, "Idempotency-Key deve conter de 1 a 128 caracteres não brancos");
    }

    @ExceptionHandler({PurchaseConflictException.class, CreditConflictException.class})
    ResponseEntity<ProblemDetail> handleIdempotencyConflict(RuntimeException exception) {
        return problem(HttpStatus.CONFLICT, "Idempotency-Key já foi usada com outra requisição");
    }

    @ExceptionHandler(PurchaseRejectedException.class)
    ResponseEntity<ProblemDetail> handlePurchaseRejected(PurchaseRejectedException exception) {
        return problem(HttpStatus.UNPROCESSABLE_ENTITY, "Compra incompatível com a categoria ou saldo disponível");
    }

    @ExceptionHandler(PendingPurchaseConflictException.class)
    ResponseEntity<ProblemDetail> handlePendingPurchaseConflict(PendingPurchaseConflictException exception) {
        return problem(HttpStatus.CONFLICT, "Compra pendente expirada ou usada; informe uma nova Idempotency-Key");
    }

    @ExceptionHandler(PendingQuotaExceededException.class)
    ResponseEntity<ProblemDetail> handlePendingQuotaExceeded(PendingQuotaExceededException exception) {
        return problem(HttpStatus.CONFLICT, "Há confirmações pendentes demais para esta carteira");
    }

    @ExceptionHandler(ConfirmationNotFoundException.class)
    ResponseEntity<ProblemDetail> handleConfirmationNotFound(ConfirmationNotFoundException exception) {
        return problem(HttpStatus.NOT_FOUND, "Confirmação não encontrada");
    }

    @ExceptionHandler(ConfirmationForbiddenException.class)
    ResponseEntity<ProblemDetail> handleConfirmationForbidden(ConfirmationForbiddenException exception) {
        return problem(HttpStatus.FORBIDDEN, "Acesso negado");
    }

    @ExceptionHandler(ConfirmationExpiredException.class)
    ResponseEntity<ProblemDetail> handleConfirmationExpired(ConfirmationExpiredException exception) {
        return problem(HttpStatus.CONFLICT, "Confirmação expirada ou já utilizada");
    }

    @ExceptionHandler(ConfirmationExhaustedException.class)
    ResponseEntity<ProblemDetail> handleConfirmationExhausted(ConfirmationExhaustedException exception) {
        return problem(HttpStatus.LOCKED, "Confirmação esgotada");
    }

    @ExceptionHandler(ConfirmationCodeInvalidException.class)
    ResponseEntity<ProblemDetail> handleConfirmationCodeInvalid(ConfirmationCodeInvalidException exception) {
        return problem(HttpStatus.UNAUTHORIZED, "Código de confirmação inválido");
    }

    @ExceptionHandler(ConfirmationInsufficientBalanceException.class)
    ResponseEntity<ProblemDetail> handleConfirmationInsufficientBalance(ConfirmationInsufficientBalanceException exception) {
        return problem(HttpStatus.UNPROCESSABLE_ENTITY, "Saldo insuficiente para confirmar a compra");
    }

    @ExceptionHandler(ReversalNotFoundException.class)
    ResponseEntity<ProblemDetail> handleReversalNotFound(ReversalNotFoundException exception) {
        return problem(HttpStatus.NOT_FOUND, "Compra não encontrada");
    }

    @ExceptionHandler(ReversalInvalidTypeException.class)
    ResponseEntity<ProblemDetail> handleReversalInvalidType(ReversalInvalidTypeException exception) {
        return problem(HttpStatus.UNPROCESSABLE_ENTITY, "Somente lançamentos de compra podem ser estornados");
    }

    @ExceptionHandler(ReversalForbiddenException.class)
    ResponseEntity<ProblemDetail> handleReversalForbidden(ReversalForbiddenException exception) {
        return problem(HttpStatus.FORBIDDEN, "Acesso negado");
    }

    @ExceptionHandler(ReversalConflictException.class)
    ResponseEntity<ProblemDetail> handleReversalConflict(ReversalConflictException exception) {
        return problem(HttpStatus.CONFLICT, "Compra já estornada");
    }

    @ExceptionHandler(InvalidPageRequestException.class)
    ResponseEntity<ProblemDetail> handleInvalidPageRequest(InvalidPageRequestException exception) {
        return problem(HttpStatus.BAD_REQUEST, "Parâmetros de paginação inválidos");
    }

    @ExceptionHandler(InvalidCreditAmountException.class)
    ResponseEntity<ProblemDetail> handleInvalidCreditAmount(InvalidCreditAmountException exception) {
        return problem(HttpStatus.BAD_REQUEST, "valorCentavos deve ser maior que zero");
    }

    @ExceptionHandler(CreditLimitExceededException.class)
    ResponseEntity<ProblemDetail> handleCreditLimitExceeded(CreditLimitExceededException exception) {
        return problem(HttpStatus.UNPROCESSABLE_ENTITY, exception.getMessage());
    }

    @ExceptionHandler(BalanceLimitExceededException.class)
    ResponseEntity<ProblemDetail> handleBalanceLimitExceeded(BalanceLimitExceededException exception) {
        return problem(HttpStatus.UNPROCESSABLE_ENTITY, "O saldo da carteira ultrapassaria o valor máximo suportado");
    }

    @ExceptionHandler(WalletLockTimeoutException.class)
    ResponseEntity<ProblemDetail> handleWalletLockTimeout(WalletLockTimeoutException exception) {
        return problem(HttpStatus.SERVICE_UNAVAILABLE, "Operação temporariamente ocupada; tente novamente.");
    }

    @ExceptionHandler(AttemptNotFoundException.class)
    ResponseEntity<ProblemDetail> handleAttemptNotFound(AttemptNotFoundException exception) {
        return problem(HttpStatus.NOT_FOUND, "Tentativa não encontrada");
    }

    @ExceptionHandler(InvalidOperationDayException.class)
    ResponseEntity<ProblemDetail> handleInvalidOperationDay(InvalidOperationDayException exception) {
        return problem(HttpStatus.BAD_REQUEST, "Informe dia no formato AAAA-MM-DD");
    }

    @ExceptionHandler(InvalidAttemptQueryException.class)
    ResponseEntity<ProblemDetail> handleInvalidAttemptQuery(InvalidAttemptQueryException exception) {
        return problem(HttpStatus.BAD_REQUEST, "Parâmetros de consulta inválidos");
    }

    @ExceptionHandler(AttemptEvidenceUnavailableException.class)
    ResponseEntity<ProblemDetail> handleAttemptEvidenceUnavailable(AttemptEvidenceUnavailableException exception) {
        return problem(HttpStatus.SERVICE_UNAVAILABLE, "Evidência temporariamente indisponível; tente novamente.");
    }

    @Override
    protected ResponseEntity<Object> handleExceptionInternal(Exception exception, Object body,
            HttpHeaders headers, HttpStatusCode status, WebRequest request) {
        ProblemDetail problem;
        if (body instanceof ProblemDetail problemDetail) {
            problem = problemDetail;
        } else {
            problem = ProblemDetail.forStatus(status);
        }
        problem.setDetail(safeDetail(exception));
        HttpHeaders responseHeaders = new HttpHeaders();
        responseHeaders.putAll(headers);
        responseHeaders.setContentType(new MediaType(MediaType.APPLICATION_PROBLEM_JSON, StandardCharsets.UTF_8));
        return super.handleExceptionInternal(exception, problem, responseHeaders, status, request);
    }

    private String safeDetail(Exception exception) {
        if (exception instanceof MethodArgumentNotValidException validationException) {
            String errors = validationException.getBindingResult().getFieldErrors().stream()
                    .map(error -> error.getField() + ": " + error.getDefaultMessage())
                    .distinct()
                    .collect(Collectors.joining("; "));
            return errors.isBlank() ? "Corpo da requisição inválido." : "Corpo da requisição inválido: " + errors;
        }
        return "A requisição não pôde ser processada.";
    }

    private ResponseEntity<ProblemDetail> problem(HttpStatus status, String detail) {
        ProblemDetail body = ProblemDetail.forStatusAndDetail(status, detail);
        body.setTitle(status.getReasonPhrase());
        return ResponseEntity.status(status)
                .contentType(new MediaType(MediaType.APPLICATION_PROBLEM_JSON, StandardCharsets.UTF_8))
                .body(body);
    }
}
