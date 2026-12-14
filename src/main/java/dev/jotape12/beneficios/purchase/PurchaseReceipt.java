package dev.jotape12.beneficios.purchase;

import java.time.Instant;
import java.util.UUID;

public record PurchaseReceipt(long lancamentoId, UUID carteiraId, long valorCentavos, Instant criadoEm) {
}
