package dev.jotape12.beneficios.auth;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record LoginRequest(@NotBlank String username,
        @NotBlank(message = "não pode ficar em branco")
        @Size(min = 8, message = "deve conter ao menos 8 caracteres") String password) { }
