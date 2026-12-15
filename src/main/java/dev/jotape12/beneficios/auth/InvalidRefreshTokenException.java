package dev.jotape12.beneficios.auth;

/** Mesma mensagem para token inexistente, expirado, revogado ou reutilizado (não revela existência). */
public class InvalidRefreshTokenException extends RuntimeException {
    public InvalidRefreshTokenException() { super("Refresh token inválido ou expirado"); }
}
