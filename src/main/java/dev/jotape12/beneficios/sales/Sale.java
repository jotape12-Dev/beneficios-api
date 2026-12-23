package dev.jotape12.beneficios.sales;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;

/** Sem carteira nem colaborador: o histórico e o estorno não precisam deles. */
public record Sale(
        @Schema(description = "Identificador usado em POST /compras/{id}/estorno", requiredMode = Schema.RequiredMode.REQUIRED)
        long lancamentoId,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) long valorCentavos,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) Instant criadoEm,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) boolean estornada,
        @Schema(description = "Ausente enquanto a venda não foi estornada") Instant estornadaEm) { }
