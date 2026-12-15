package dev.jotape12.beneficios.purchase;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.UUID;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.junit.jupiter.api.Test;

class OtpCodeGeneratorTest {
    private static final String OTP_KEY = "test-only-otp-secret-different-and-at-least-32-bytes";
    private static final String JWT_KEY = "test-only-secret-with-at-least-48-bytes-long-for-hmac";

    @Test
    void canonicalHmacMatchesKnownVectorAndPreservesLeadingZero() {
        OtpCodeGenerator generator = new OtpCodeGenerator(OTP_KEY, JWT_KEY);

        assertThat(generator.derive(UUID.fromString("00000000-0000-0000-0000-000000000111"),
                UUID.fromString("00000000-0000-0000-0000-000000000008"), Instant.parse("2025-01-01T00:00:00Z")))
                .isEqualTo("098831");
        assertThat(generator.toString()).doesNotContain(OTP_KEY);
    }

    @Test
    void otpKeyMustBeLongEnoughAndDifferentFromJwtSecret() {
        assertThatThrownBy(() -> new OtpCodeGenerator("short", JWT_KEY)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new OtpCodeGenerator(JWT_KEY, JWT_KEY)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void applicationConfigurationFailsFastWhenOtpKeyEqualsJwtSecret() {
        new ApplicationContextRunner()
                .withUserConfiguration(OtpConfiguration.class)
                .withPropertyValues("app.compra.otp-key=" + JWT_KEY, "app.jwt.secret=" + JWT_KEY)
                .run(context -> assertThat(context).hasFailed());
    }
}
