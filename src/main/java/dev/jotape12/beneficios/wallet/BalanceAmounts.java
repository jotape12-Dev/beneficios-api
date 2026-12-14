package dev.jotape12.beneficios.wallet;

import java.math.BigDecimal;

public final class BalanceAmounts {
    private BalanceAmounts() { }

    public static long exactLong(BigDecimal amount) {
        return amount.longValueExact();
    }
}
