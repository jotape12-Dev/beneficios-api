package dev.jotape12.beneficios.auth;

import jakarta.validation.constraints.NotBlank;

public record RefreshTokenRequest(@NotBlank(message = "não pode ficar em branco") String refreshToken) {
    @Override
    public String toString() { return "RefreshTokenRequest[refreshToken=<redacted>]"; }
}
