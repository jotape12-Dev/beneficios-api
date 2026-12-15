package dev.jotape12.beneficios.attempt;

/** Estado canônico (contracts/java-attempts.openapi.yaml). BLOCKED da SPEC não existe no domínio. */
public enum AttemptStatus { APPROVED, DECLINED, PENDING_CONFIRMATION, EXPIRED, EXHAUSTED, REVERSED }
