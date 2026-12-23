package dev.jotape12.beneficios.wallet;

import java.math.BigDecimal;
import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
import java.util.Locale;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Tetos comerciais, só para crédito: estorno devolve dinheiro que já era da carteira. */
@Component
public class CreditLimits {
    private final long maxCredit;
    private final long maxBalance;

    public CreditLimits(@Value("${app.credito.limite-centavos}") long maxCredit,
            @Value("${app.credito.saldo-limite-centavos}") long maxBalance) {
        if (maxCredit <= 0 || maxBalance <= 0) {
            throw new IllegalArgumentException("app.credito.limite-centavos e app.credito.saldo-limite-centavos "
                    + "devem ser maiores que zero");
        }
        this.maxCredit = maxCredit;
        this.maxBalance = maxBalance;
    }

    void checkAmount(long amount) {
        if (amount > maxCredit) {
            throw new CreditLimitExceededException("Cada crédito pode ser de no máximo " + reais(maxCredit));
        }
    }

    void checkBalance(BigDecimal balance, long amount) {
        if (balance.add(BigDecimal.valueOf(amount)).compareTo(BigDecimal.valueOf(maxBalance)) > 0) {
            throw new CreditLimitExceededException(
                    "O crédito deixaria o saldo da carteira acima do máximo de " + reais(maxBalance));
        }
    }

    private static String reais(long cents) {
        DecimalFormatSymbols symbols = new DecimalFormatSymbols(Locale.ROOT);
        symbols.setGroupingSeparator('.');
        symbols.setDecimalSeparator(',');
        return "R$ " + new DecimalFormat("#,##0.00", symbols).format(BigDecimal.valueOf(cents, 2));
    }
}
