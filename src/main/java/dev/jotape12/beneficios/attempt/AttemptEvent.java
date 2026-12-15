package dev.jotape12.beneficios.attempt;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.util.UUID;

/** Evento da tentativa. {@code status} é o do EVENTO, que pode diferir do status atual da tentativa. */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record AttemptEvent(
        UUID eventId,
        int sequence,
        AttemptEventType type,
        AttemptStatus status,
        @Schema(nullable = true) AttemptReason reasonCode,
        Instant occurredAt,
        Instant recordedAt) { }
