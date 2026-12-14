package dev.jotape12.beneficios.purchase;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import java.util.UUID;

public record PurchaseRequest(
        @NotNull(message = "não pode ficar em branco") UUID carteiraId,
        @NotNull(message = "não pode ficar em branco") @Positive(message = "deve ser maior que zero") Long valorCentavos) {
}
