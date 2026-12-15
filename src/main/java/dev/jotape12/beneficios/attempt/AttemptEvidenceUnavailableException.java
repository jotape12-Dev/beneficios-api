package dev.jotape12.beneficios.attempt;

/** Falha técnica de leitura (lock/banco). Não é recusa financeira nem ausência de tentativa. */
public class AttemptEvidenceUnavailableException extends RuntimeException { }
