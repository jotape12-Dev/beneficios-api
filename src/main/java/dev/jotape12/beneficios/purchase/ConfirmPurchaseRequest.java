package dev.jotape12.beneficios.purchase;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;

public record ConfirmPurchaseRequest(
        @NotNull(message = "deve ser informado") @Pattern(regexp = "^[0-9]{6}$", message = "deve conter seis dígitos")
        String codigo) {
    @Override
    public String toString() { return "ConfirmPurchaseRequest[codigo=REDACTED]"; }
}
