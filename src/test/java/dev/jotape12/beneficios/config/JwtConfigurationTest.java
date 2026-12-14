package dev.jotape12.beneficios.config;

import static org.assertj.core.api.Assertions.assertThat;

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
}
