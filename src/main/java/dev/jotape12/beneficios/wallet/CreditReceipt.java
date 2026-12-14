package dev.jotape12.beneficios.wallet;

import java.util.UUID;

public record CreditReceipt(long lancamentoId, UUID carteiraId, long valorCentavos) { }
