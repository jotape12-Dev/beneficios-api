package dev.jotape12.beneficios.wallet;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;

public record CreditRequest(@NotNull @Positive Long valorCentavos) { }
