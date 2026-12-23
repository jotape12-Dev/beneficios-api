package dev.jotape12.beneficios.wallet;

import java.math.BigDecimal;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

/** O saldo é exposto como {@code long}: nenhum lançamento positivo pode levá-lo além de {@link Long#MAX_VALUE}. */
public final class BalanceLimit {
    private static final BigDecimal MAX_BALANCE = BigDecimal.valueOf(Long.MAX_VALUE);

    private BalanceLimit() { }

    /** Chame com a carteira já travada ({@code FOR UPDATE}) e na mesma transação do lançamento. Devolve o saldo atual. */
    public static BigDecimal requireRoomFor(JdbcTemplate jdbc, UUID walletId, long amount) {
        BigDecimal balance = jdbc.queryForObject("SELECT COALESCE(SUM(CASE WHEN tipo IN ('CREDITO','ESTORNO') "
                + "THEN valor_centavos WHEN tipo='DEBITO' THEN -valor_centavos ELSE 0 END),0) "
                + "FROM lancamento WHERE carteira_id = ?", BigDecimal.class, walletId);
        if (balance.add(BigDecimal.valueOf(amount)).compareTo(MAX_BALANCE) > 0) {
            throw new BalanceLimitExceededException();
        }
        return balance;
    }
}
