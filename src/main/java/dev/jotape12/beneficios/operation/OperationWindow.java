package dev.jotape12.beneficios.operation;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Contagens de um estabelecimento em uma hora. Os nulos vão no JSON de propósito: o leitor do BI exige todos os
 * campos, e nulo significa "suprimido" ou, nos campos de {@code notMeasured}, "o Java não observa".
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record OperationWindow(String source, UUID merchantId, String category, Instant windowStartUtc, Instant windowEndUtc,
        String timezone, boolean partial, Integer approvals, Integer confirmedTechnicalFailures,
        Integer operationalEligibleAttempts, Integer personalDeclines, Integer categoryDeclines,
        Integer pendingOrExpiredCount, Integer unknownCauses, double dataCoverageRatio, int minDisclosureThreshold,
        boolean suppressedBelowMinDisclosure, List<String> notMeasured) {
    static final int MIN_DISCLOSURE = 5;
    private static final List<String> NOT_MEASURED = List.of("confirmedTechnicalFailures", "operationalEligibleAttempts");

    static OperationWindow of(UUID merchantId, String category, Instant start, Instant end, String timezone,
            boolean partial, double coverage, Counts counts) {
        int total = counts.total();
        boolean suppressed = total > 0 && total < MIN_DISCLOSURE;
        return new OperationWindow("JAVA", merchantId, category, start, end, timezone, partial,
                suppressed ? null : counts.approvals(), null, null,
                suppressed ? null : counts.personalDeclines(), suppressed ? null : counts.categoryDeclines(),
                suppressed ? null : counts.pending(), suppressed ? null : counts.unknown(),
                coverage, MIN_DISCLOSURE, suppressed, NOT_MEASURED);
    }

    record Counts(int approvals, int personalDeclines, int categoryDeclines, int pending, int unknown) {
        static final Counts NONE = new Counts(0, 0, 0, 0, 0);

        int total() { return approvals + personalDeclines + categoryDeclines + pending + unknown; }
    }
}
