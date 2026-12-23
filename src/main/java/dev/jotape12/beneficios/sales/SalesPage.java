package dev.jotape12.beneficios.sales;

import java.util.List;

public record SalesPage(List<Sale> content, int number, int size, long totalElements, int totalPages) { }
