package dev.jotape12.beneficios.wallet;

import static org.assertj.core.api.Assertions.assertThat;

import jakarta.validation.Validation;
import jakarta.validation.Validator;
import org.junit.jupiter.api.Test;

class CreditRequestTest {
    private final Validator validator = Validation.buildDefaultValidatorFactory().getValidator();

    @Test
    void acceptsPositiveLongCentAmount() {
        assertThat(validator.validate(new CreditRequest(1L))).isEmpty();
    }

    @Test
    void rejectsNullZeroAndNegativeAmounts() {
        assertThat(validator.validate(new CreditRequest(null))).hasSize(1);
        assertThat(validator.validate(new CreditRequest(0L))).hasSize(1);
        assertThat(validator.validate(new CreditRequest(-1L))).hasSize(1);
    }
}
