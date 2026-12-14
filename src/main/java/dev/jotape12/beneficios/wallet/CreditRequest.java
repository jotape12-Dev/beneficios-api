package dev.jotape12.beneficios.wallet;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;

public record CreditRequest(
        @NotNull(message = "não pode ser nulo")
        @Positive(message = "deve ser maior que zero") Long valorCentavos) { }
