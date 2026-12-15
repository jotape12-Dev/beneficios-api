package dev.jotape12.beneficios.auth;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record RefreshTokenRequest(@NotBlank(message = "não pode ficar em branco")
        @Size(max = 128, message = "deve ter no máximo 128 caracteres") String refreshToken) {
    @Override
    public String toString() { return "RefreshTokenRequest[refreshToken=<redacted>]"; }
}
