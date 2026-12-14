package dev.jotape12.beneficios.purchase;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import java.util.UUID;

public record PurchaseRequest(
        @NotNull(message = "não pode ser nulo") UUID carteiraId,
        @NotNull(message = "não pode ser nulo") @Positive(message = "deve ser maior que zero") Long valorCentavos) {
}
