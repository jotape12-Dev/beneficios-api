package dev.jotape12.beneficios.purchase;

import java.time.Instant;
import java.util.UUID;

public record PendingPurchaseReceipt(UUID compraPendenteId, Instant expiraEm) { }
