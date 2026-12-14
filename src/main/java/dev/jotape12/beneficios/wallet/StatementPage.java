package dev.jotape12.beneficios.wallet;

import java.util.List;

public record StatementPage(List<LedgerEntry> content, int number, int size,
        long totalElements, int totalPages) { }
