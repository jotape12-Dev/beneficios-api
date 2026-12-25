package dev.jotape12.beneficios.wallet;

/** Resposta HTTP do crédito, gravada na primeira vez e devolvida sem mudança nas repetições. */
public record CreditResponse(int status, String body) { }
