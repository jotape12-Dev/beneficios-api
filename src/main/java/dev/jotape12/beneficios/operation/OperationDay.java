package dev.jotape12.beneficios.operation;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

public record OperationDay(LocalDate day, String timezone, Instant generatedAtUtc, List<OperationWindow> windows) { }
