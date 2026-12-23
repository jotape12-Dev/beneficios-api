package dev.jotape12.beneficios.health;

import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Consulta o banco com prazo próprio. A rota é pública, então chamadas simultâneas dividem a mesma
 * consulta: a saúde ocupa no máximo uma conexão do pool, e com o banco fora ninguém espera os 30 s do Hikari.
 */
@Component
public class DatabaseProbe {
    private static final Logger LOG = LoggerFactory.getLogger(DatabaseProbe.class);
    private final Runnable query;
    private final Duration timeout;
    private final ExecutorService executor = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "health-db");
        thread.setDaemon(true);
        return thread;
    });
    private CompletableFuture<Void> running;

    @Autowired
    public DatabaseProbe(JdbcTemplate jdbc) {
        this(() -> check(jdbc), Duration.ofSeconds(2));
    }

    DatabaseProbe(Runnable query, Duration timeout) {
        this.query = query;
        this.timeout = timeout;
    }

    /** isValid limita a leitura do socket; um SELECT comum poderia ficar preso numa conexão morta e manter o 503. */
    private static void check(JdbcTemplate jdbc) {
        Boolean valid = jdbc.execute((ConnectionCallback<Boolean>) connection -> connection.isValid(5));
        if (!Boolean.TRUE.equals(valid)) {
            throw new IllegalStateException("Conexão inválida");
        }
    }

    public boolean isUp() {
        try {
            current().get(timeout.toMillis(), TimeUnit.MILLISECONDS);
            return true;
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            return false;
        } catch (ExecutionException | TimeoutException exception) {
            // Só o tipo: a mensagem do driver pode trazer host, porta e usuário.
            Throwable cause = exception.getCause() == null ? exception : exception.getCause();
            LOG.warn("Banco indisponível na verificação de saúde ({})", cause.getClass().getSimpleName());
            return false;
        }
    }

    private synchronized CompletableFuture<Void> current() {
        if (running == null || running.isDone()) {
            running = CompletableFuture.runAsync(query, executor);
        }
        return running;
    }

    @PreDestroy
    void close() {
        executor.shutdownNow();
    }
}
