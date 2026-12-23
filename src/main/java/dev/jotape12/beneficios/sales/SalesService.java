package dev.jotape12.beneficios.sales;

import dev.jotape12.beneficios.wallet.InvalidPageRequestException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class SalesService {
    private static final int MAX_PAGE_SIZE = 100;
    private final JdbcTemplate jdbc;

    public SalesService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional(readOnly = true)
    public SalesPage list(UUID establishmentId, int page, int size) {
        if (page < 0 || size < 1 || size > MAX_PAGE_SIZE) {
            throw new InvalidPageRequestException();
        }
        long total = jdbc.queryForObject("SELECT COUNT(*) FROM lancamento "
                + "WHERE estabelecimento_id = ? AND tipo = 'DEBITO'", Long.class, establishmentId);
        List<Sale> sales = jdbc.query("SELECT venda.id, venda.valor_centavos, venda.criado_em, "
                        + "estorno.criado_em AS estornada_em FROM lancamento venda "
                        + "LEFT JOIN lancamento estorno ON estorno.lancamento_estornado_id = venda.id "
                        + "WHERE venda.estabelecimento_id = ? AND venda.tipo = 'DEBITO' "
                        + "ORDER BY venda.criado_em DESC, venda.id DESC LIMIT ? OFFSET ?",
                (result, row) -> {
                    OffsetDateTime reversedAt = result.getObject("estornada_em", OffsetDateTime.class);
                    Instant reversal = reversedAt == null ? null : reversedAt.toInstant();
                    return new Sale(result.getLong("id"), result.getLong("valor_centavos"),
                            result.getObject("criado_em", OffsetDateTime.class).toInstant(), reversal != null, reversal);
                }, establishmentId, size, (long) page * size);
        return new SalesPage(sales, page, size, total, (int) ((total + size - 1) / size));
    }
}
