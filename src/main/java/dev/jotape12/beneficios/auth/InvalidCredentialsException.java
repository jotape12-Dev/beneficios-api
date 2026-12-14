package dev.jotape12.beneficios.auth;

public class InvalidCredentialsException extends RuntimeException {
    public InvalidCredentialsException() { super("Usuário ou senha inválidos"); }
}
