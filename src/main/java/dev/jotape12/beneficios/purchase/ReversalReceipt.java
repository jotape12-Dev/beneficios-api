package dev.jotape12.beneficios.purchase;

import java.time.Instant;

public record ReversalReceipt(long estornoId, long compraId, long valorCentavos, Instant criadoEm) {
}
