package dev.jotape12.beneficios.wallet;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import org.junit.jupiter.api.Test;

class BalanceAmountsTest {
    @Test
    void convertsPostgresNumericSumBeyondIntegerRangeWithoutTruncation() {
        assertThat(BalanceAmounts.exactLong(new BigDecimal("4000000000"))).isEqualTo(4_000_000_000L);
    }

    @Test
    void rejectsDatabaseSumOutsideLongRangeInsteadOfOverflowing() {
        assertThatThrownBy(() -> BalanceAmounts.exactLong(new BigDecimal("9223372036854775808")))
                .isInstanceOf(ArithmeticException.class);
    }
}
