package dev.jotape12.beneficios.auth;

import jakarta.validation.constraints.NotBlank;

public record LoginRequest(@NotBlank(message = "não pode ficar em branco") String username,
        @NotBlank(message = "não pode ficar em branco") String password) { }
