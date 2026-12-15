package dev.jotape12.beneficios.auth;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import java.time.Clock;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

class RefreshTokenPropertiesTest {
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);

    @Test
    void absoluteTtlSmallerThanRefreshTtlFailsFast() {
        assertThatThrownBy(() -> new RefreshTokenService(jdbc, Clock.systemUTC(), Duration.ofDays(7), Duration.ofDays(1), "5s"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("refresh-absolute-ttl");
    }

    @Test
    void equalOrLargerAbsoluteTtlIsAccepted() {
        assertThatCode(() -> new RefreshTokenService(jdbc, Clock.systemUTC(), Duration.ofDays(7), Duration.ofDays(7), "5s"))
                .doesNotThrowAnyException();
        assertThatCode(() -> new RefreshTokenService(jdbc, Clock.systemUTC(), Duration.ofDays(7), Duration.ofDays(30), "5s"))
                .doesNotThrowAnyException();
    }
}
