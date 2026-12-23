package dev.jotape12.beneficios.sales;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import java.util.UUID;
import org.springframework.http.ProblemDetail;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** O estabelecimento vem só do JWT (claim {@code uid}); nenhum parâmetro o identifica. */
@RestController
@RequestMapping("/estabelecimentos/me/vendas")
public class SalesController {
    private static final String PROBLEM = "application/problem+json";
    private final SalesService sales;

    public SalesController(SalesService sales) {
        this.sales = sales;
    }

    @GetMapping
    @PreAuthorize("hasRole('ESTABELECIMENTO')")
    @Operation(operationId = "listMySales", summary = "Lista as vendas concluídas do estabelecimento autenticado",
            description = "Mais recentes primeiro. Inclui vendas estornadas e não inclui compras pendentes nem recusadas.")
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "Página de vendas"),
            @ApiResponse(responseCode = "400", description = "Paginação inválida",
                    content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ProblemDetail.class))),
            @ApiResponse(responseCode = "401", description = "Sessão ausente ou inválida",
                    content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ProblemDetail.class))),
            @ApiResponse(responseCode = "403", description = "Perfil diferente de ESTABELECIMENTO",
                    content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ProblemDetail.class)))})
    public SalesPage list(@Parameter(hidden = true) @AuthenticationPrincipal Jwt jwt,
            @Parameter(description = "Página, a partir de 0") @RequestParam(defaultValue = "0") int page,
            @Parameter(description = "1..100, padrão 20") @RequestParam(defaultValue = "20") int size) {
        return sales.list(UUID.fromString(jwt.getClaimAsString("uid")), page, size);
    }
}
