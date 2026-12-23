package dev.jotape12.beneficios.wallet;

import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import org.junit.jupiter.api.Test;

class CreditLimitsTest {
    @Test
    void messagesFollowTheConfiguredValues() {
        CreditLimits limits = new CreditLimits(5, 123_456_789);

        assertThatThrownBy(() -> limits.checkAmount(6))
                .isInstanceOf(CreditLimitExceededException.class).hasMessage("Cada crédito pode ser de no máximo R$ 0,05");
        assertThatThrownBy(() -> limits.checkBalance(new BigDecimal("123456789"), 1))
                .isInstanceOf(CreditLimitExceededException.class)
                .hasMessage("O crédito deixaria o saldo da carteira acima do máximo de R$ 1.234.567,89");
    }

    @Test
    void refusesToStartWithNonPositiveLimits() {
        assertThatIllegalArgumentException().isThrownBy(() -> new CreditLimits(0, 1));
        assertThatIllegalArgumentException().isThrownBy(() -> new CreditLimits(1, -1));
    }
}
