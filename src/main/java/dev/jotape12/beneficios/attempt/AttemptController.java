package dev.jotape12.beneficios.attempt;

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
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Tentativas de compra do PRÓPRIO colaborador (contrato: contracts/java-attempts.openapi.yaml).
 * O titular vem só do JWT (claim {@code uid}); nenhum parâmetro identifica titular.
 */
@RestController
@RequestMapping("/carteiras/me/tentativas")
public class AttemptController {
    private static final String PROBLEM = "application/problem+json";
    private final AttemptQueryService attempts;

    public AttemptController(AttemptQueryService attempts) { this.attempts = attempts; }

    @GetMapping
    @PreAuthorize("hasRole('COLABORADOR')")
    @Operation(operationId = "listMyAttempts", summary = "Lista tentativas de compra do titular autenticado")
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "Página de tentativas (projeção mínima)"),
            @ApiResponse(responseCode = "400", description = "Parâmetros inválidos",
                    content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ProblemDetail.class))),
            @ApiResponse(responseCode = "401", description = "Sessão ausente/inválida; não é recusa financeira",
                    content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ProblemDetail.class))),
            @ApiResponse(responseCode = "403", description = "Perfil diferente de COLABORADOR",
                    content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ProblemDetail.class))),
            @ApiResponse(responseCode = "503", description = "Falha técnica; não é recusa",
                    content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ProblemDetail.class)))})
    public AttemptPage list(@AuthenticationPrincipal Jwt jwt,
            @Parameter(description = "Início da janela (UTC, inclusivo)") @RequestParam(required = false) String from,
            @Parameter(description = "Fim da janela (UTC, exclusivo); janela máxima 30 dias") @RequestParam(required = false) String to,
            @Parameter(description = "Cursor opaco de nextCursor") @RequestParam(required = false) String cursor,
            @Parameter(description = "1..50, padrão 20") @RequestParam(required = false) Integer limit) {
        return attempts.list(ownerId(jwt), from, to, cursor, limit);
    }

    @GetMapping("/{attemptId}")
    @PreAuthorize("hasRole('COLABORADOR')")
    @Operation(operationId = "getMyAttempt", summary = "Detalhe de uma tentativa do titular autenticado")
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "Tentativa com eventos sequenciados"),
            @ApiResponse(responseCode = "401", description = "Sessão ausente/inválida; não é recusa financeira",
                    content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ProblemDetail.class))),
            @ApiResponse(responseCode = "403", description = "Perfil diferente de COLABORADOR",
                    content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ProblemDetail.class))),
            @ApiResponse(responseCode = "404", description = "Tentativa inexistente OU de outro titular (corpo idêntico)",
                    content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ProblemDetail.class))),
            @ApiResponse(responseCode = "503", description = "Falha técnica; não é recusa",
                    content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ProblemDetail.class)))})
    public AttemptDetail detail(@AuthenticationPrincipal Jwt jwt,
            @Parameter(schema = @Schema(type = "string", format = "uuid")) @PathVariable String attemptId) {
        return attempts.detail(ownerId(jwt), attemptId);
    }

    private UUID ownerId(Jwt jwt) { return UUID.fromString(jwt.getClaimAsString("uid")); }
}
