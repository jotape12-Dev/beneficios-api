package dev.jotape12.beneficios.attempt;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** Detalhe (AttemptSummary + campos abaixo). Nunca contém código OTP, Idempotency-Key, hash ou token. */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record AttemptDetail(
        UUID attemptId,
        AttemptStatus status,
        @Schema(nullable = true) AttemptReason reasonCode,
        Instant occurredAt,
        long amountCents,
        @Schema(allowableValues = "BRL") String currency,
        @Schema(allowableValues = {"REFEICAO", "ALIMENTACAO"}) String walletCategory,
        @Schema(allowableValues = {"REFEICAO", "ALIMENTACAO"}) String acceptedCategory,
        UUID merchantId,
        int version,
        Instant asOf,
        @Schema(allowableValues = {"RECORDED", "PROJECTED_EXPIRY"}) String statusSource,
        @Schema(nullable = true) String ruleVersion,
        @Schema(nullable = true, description = "Só quando reasonCode = INSUFFICIENT_FUNDS no evento DECIDED")
        Long availableCentsAtDecision,
        @Schema(nullable = true) Long ledgerEntryId,
        @Schema(nullable = true) Long reversalLedgerEntryId,
        @Schema(nullable = true) Instant pendingExpiresAt,
        List<AttemptEvent> events) { }
