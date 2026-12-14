package dev.jotape12.beneficios.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

class JwtConfigurationTest {
    @Test
    void missingJwtSecretFailsContextStartup() {
        new ApplicationContextRunner().withUserConfiguration(JwtConfiguration.class)
                .run(context -> assertThat(context).hasFailed());
    }

    @Test
    void shortJwtSecretFailsContextStartup() {
        new ApplicationContextRunner().withUserConfiguration(JwtConfiguration.class)
                .withPropertyValues("app.jwt.secret=too-short")
                .run(context -> assertThat(context).hasFailed());
    }

    @Test
    void thirtyOneByteSecretFailsButThirtyTwoBytesStarts() {
        JwtConfiguration configuration = new JwtConfiguration();
        assertThatThrownBy(() -> configuration.jwtSecretKey("a".repeat(31)))
                .isInstanceOf(IllegalStateException.class);
        assertThatCode(() -> configuration.jwtSecretKey("a".repeat(32))).doesNotThrowAnyException();
    }

    @Test
    void thirtyTwoWhitespaceBytesAreRejected() {
        assertThatThrownBy(() -> new JwtConfiguration().jwtSecretKey(" ".repeat(32)))
                .isInstanceOf(IllegalStateException.class);
    }
}
