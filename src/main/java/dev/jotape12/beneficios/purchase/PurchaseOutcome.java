package dev.jotape12.beneficios.purchase;

import dev.jotape12.beneficios.attempt.AttemptReason;

/** Resultado de domínio da compra: recusas previstas não lançam exceção dentro da transação. */
public sealed interface PurchaseOutcome {
    /** 201 (débito), 202 (pendência) ou replay de um deles. */
    record Completed(PurchaseResponse response) implements PurchaseOutcome { }

    /** Recusa de negócio já confirmada no banco (sem débito); a fachada traduz para HTTP. */
    record Declined(AttemptReason reason) implements PurchaseOutcome { }
}
