package dev.jotape12.beneficios.wallet;

import java.time.Instant;
import java.util.UUID;

public record LedgerEntry(long id, UUID carteiraId, String tipo, long valorCentavos,
        UUID estabelecimentoId, Long lancamentoEstornadoId, Instant criadoEm) { }
