package dev.jotape12.beneficios.purchase;

import java.time.Instant;
import java.util.UUID;

public record ConfirmationView(UUID compraPendenteId, UUID estabelecimentoId, String categoria,
        long valorCentavos, String codigo, Instant expiraEm) {
    @Override
    public String toString() {
        return "ConfirmationView[compraPendenteId=" + compraPendenteId + ", estabelecimentoId="
                + estabelecimentoId + ", categoria=" + categoria + ", valorCentavos=" + valorCentavos
                + ", codigo=REDACTED, expiraEm=" + expiraEm + "]";
    }
}
