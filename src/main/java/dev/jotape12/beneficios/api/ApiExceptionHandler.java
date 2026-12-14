package dev.jotape12.beneficios.api;

import dev.jotape12.beneficios.auth.InvalidCredentialsException;
import dev.jotape12.beneficios.wallet.InvalidCreditAmountException;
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

    @ExceptionHandler(WalletNotFoundException.class)
    ResponseEntity<ProblemDetail> handleWalletNotFound(WalletNotFoundException exception) {
        return problem(HttpStatus.NOT_FOUND, "Carteira não encontrada");
    }

    @ExceptionHandler(InvalidPageRequestException.class)
    ResponseEntity<ProblemDetail> handleInvalidPageRequest(InvalidPageRequestException exception) {
        return problem(HttpStatus.BAD_REQUEST, "Parâmetros de paginação inválidos");
    }

    @ExceptionHandler(InvalidCreditAmountException.class)
    ResponseEntity<ProblemDetail> handleInvalidCreditAmount(InvalidCreditAmountException exception) {
        return problem(HttpStatus.BAD_REQUEST, "valorCentavos deve ser maior que zero");
    }

    @ExceptionHandler(WalletLockTimeoutException.class)
    ResponseEntity<ProblemDetail> handleWalletLockTimeout(WalletLockTimeoutException exception) {
        return problem(HttpStatus.SERVICE_UNAVAILABLE, "A carteira está ocupada; tente novamente.");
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
