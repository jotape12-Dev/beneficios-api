package dev.jotape12.beneficios.attempt;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.util.UUID;

/** Projeção mínima (contracts/java-attempts.openapi.yaml#AttemptSummary). Nulos são emitidos explicitamente. */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record AttemptSummary(
        UUID attemptId,
        AttemptStatus status,
        @Schema(nullable = true) AttemptReason reasonCode,
        Instant occurredAt,
        long amountCents,
        @Schema(allowableValues = "BRL") String currency,
        @Schema(allowableValues = {"REFEICAO", "ALIMENTACAO"}) String walletCategory,
        @Schema(allowableValues = {"REFEICAO", "ALIMENTACAO"}) String acceptedCategory,
        @Schema(description = "id opaco do estabelecimento; sem nome de loja") UUID merchantId,
        int version) { }
