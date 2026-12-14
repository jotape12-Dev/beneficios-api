package dev.jotape12.beneficios.wallet;

import java.util.UUID;

public record WalletBalance(UUID carteiraId, String categoria, long saldoCentavos) { }
