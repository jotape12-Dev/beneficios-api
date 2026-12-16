package dev.jotape12.beneficios.attempt;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.util.List;

@JsonInclude(JsonInclude.Include.ALWAYS)
public record AttemptPage(Instant asOf, List<AttemptSummary> items, @Schema(nullable = true) String nextCursor) { }
