package dev.jotape12.beneficios.health;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class DatabaseProbeTest {
    @Test
    void followsTheDatabaseDownAndBackUp() {
        boolean[] broken = {false};
        DatabaseProbe probe = new DatabaseProbe(() -> {
            if (broken[0]) throw new IllegalStateException("jdbc:postgresql://interno:5432");
        }, Duration.ofSeconds(2));
        assertThat(probe.isUp()).isTrue();
        broken[0] = true;
        assertThat(probe.isUp()).isFalse();
        broken[0] = false;
        assertThat(probe.isUp()).isTrue();
        probe.close();
    }

    @Test
    void stuckDatabaseAnswersInTimeAndUsesASingleQuery() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger queries = new AtomicInteger();
        DatabaseProbe probe = new DatabaseProbe(() -> {
            queries.incrementAndGet();
            try {
                release.await(20, TimeUnit.SECONDS);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
            }
        }, Duration.ofMillis(500));
        ExecutorService callers = Executors.newFixedThreadPool(20);
        try {
            List<Future<Boolean>> answers = new ArrayList<>();
            for (int i = 0; i < 20; i++) answers.add(callers.submit(probe::isUp));
            for (Future<Boolean> answer : answers) assertThat(answer.get(5, TimeUnit.SECONDS)).isFalse();
            assertThat(probe.isUp()).isFalse();
            // Nada ficou na fila: ao voltar, no máximo uma consulta nova.
            release.countDown();
            assertThat(probe.isUp()).isTrue();
            assertThat(queries.get()).isLessThanOrEqualTo(2);
        } finally {
            release.countDown();
            callers.shutdownNow();
            probe.close();
        }
    }
}
