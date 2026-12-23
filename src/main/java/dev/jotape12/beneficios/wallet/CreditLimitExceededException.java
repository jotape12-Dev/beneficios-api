package dev.jotape12.beneficios.wallet;

/** Teto comercial do crédito. A mensagem é a que o cliente recebe. */
public class CreditLimitExceededException extends RuntimeException {
    public CreditLimitExceededException(String message) {
        super(message);
    }
}
