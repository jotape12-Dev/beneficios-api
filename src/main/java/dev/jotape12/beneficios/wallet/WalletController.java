package dev.jotape12.beneficios.wallet;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import jakarta.validation.Valid;
import java.util.List;
import java.util.UUID;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/carteiras")
public class WalletController {
    private static final String PROBLEM = "application/problem+json";
    private final WalletService wallets;

    public WalletController(WalletService wallets) {
        this.wallets = wallets;
    }

    @PostMapping("/{id}/creditos")
    @PreAuthorize("hasRole('RH')")
    @Operation(summary = "Credita uma carteira",
            description = "Repetir a mesma Idempotency-Key com a mesma carteira e o mesmo valor devolve a resposta "
                    + "original, sem novo lançamento. Uma recusa não consome a chave.")
    @ApiResponses({
            @ApiResponse(responseCode = "201", description = "Crédito lançado, ou repetição de um crédito já lançado",
                    content = @Content(mediaType = MediaType.APPLICATION_JSON_VALUE,
                            schema = @Schema(implementation = CreditReceipt.class))),
            @ApiResponse(responseCode = "400", description = "Idempotency-Key ausente ou inválida, corpo ou carteira malformados",
                    content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ProblemDetail.class))),
            @ApiResponse(responseCode = "401", description = "Sessão ausente ou inválida",
                    content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ProblemDetail.class))),
            @ApiResponse(responseCode = "403", description = "Perfil diferente de RH",
                    content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ProblemDetail.class))),
            @ApiResponse(responseCode = "404", description = "Carteira não encontrada",
                    content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ProblemDetail.class))),
            @ApiResponse(responseCode = "409", description = "Idempotency-Key já usada com outra carteira ou outro valor",
                    content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ProblemDetail.class))),
            @ApiResponse(responseCode = "422", description = "Crédito acima do limite, ou saldo passaria do máximo",
                    content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ProblemDetail.class))),
            @ApiResponse(responseCode = "503", description = "Espera pela trava excedida; repita com a mesma chave",
                    content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ProblemDetail.class)))})
    public ResponseEntity<String> credit(@Parameter(hidden = true) @AuthenticationPrincipal Jwt jwt,
            @Parameter(description = "Chave do crédito, única por usuário de RH", required = true,
                    schema = @Schema(type = "string", minLength = 1, maxLength = 128))
            @RequestHeader(value = "Idempotency-Key", required = false) String key,
            @PathVariable UUID id, @Valid @RequestBody CreditRequest request) {
        CreditResponse response = wallets.credit(userId(jwt), key, id, request.valorCentavos());
        return ResponseEntity.status(response.status()).contentType(MediaType.APPLICATION_JSON).body(response.body());
    }

    @GetMapping("/me/saldo")
    @PreAuthorize("hasRole('COLABORADOR')")
    public List<WalletBalance> balance(@AuthenticationPrincipal Jwt jwt) {
        return wallets.balances(userId(jwt));
    }

    @GetMapping("/me/extrato")
    @PreAuthorize("hasRole('COLABORADOR')")
    public StatementPage statement(@AuthenticationPrincipal Jwt jwt,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        return wallets.statement(userId(jwt), page, size);
    }

    private UUID userId(Jwt jwt) {
        return UUID.fromString(jwt.getClaimAsString("uid"));
    }
}
