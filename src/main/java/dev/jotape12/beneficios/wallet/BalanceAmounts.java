package dev.jotape12.beneficios.wallet;

import java.math.BigDecimal;

final class BalanceAmounts {
    private BalanceAmounts() { }

    static long exactLong(BigDecimal amount) {
        return amount.longValueExact();
    }
}
