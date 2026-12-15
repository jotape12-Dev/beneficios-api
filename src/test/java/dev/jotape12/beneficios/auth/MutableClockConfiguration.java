package dev.jotape12.beneficios.auth;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

/** Relógio controlável para testes (sem sleep). */
@TestConfiguration(proxyBeanMethods = false)
class MutableClockConfiguration {
    static final class MutableClock extends Clock {
        private volatile Instant now = Instant.now();
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
        void reset() { now = Instant.now(); }
        void advance(Duration duration) { now = now.plus(duration); }
    }

    @Bean
    @Primary
    MutableClock mutableClock() { return new MutableClock(); }
}
