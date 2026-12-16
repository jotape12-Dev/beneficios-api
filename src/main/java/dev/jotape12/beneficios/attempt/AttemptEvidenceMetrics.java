package dev.jotape12.beneficios.attempt;

import java.util.concurrent.atomic.AtomicLong;
import org.springframework.stereotype.Component;

/**
 * Contador {@code attempt_evidence_unavailable}: evidência de tentativa que não pôde ser gravada.
 * Sem actuator/micrometer no projeto: contador em memória + log WARN sem dados pessoais.
 */
@Component
public class AttemptEvidenceMetrics {
    private final AtomicLong unavailable = new AtomicLong();

    void evidenceUnavailable() { unavailable.incrementAndGet(); }

    public long evidenceUnavailableCount() { return unavailable.get(); }
}
