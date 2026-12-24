package dev.jotape12.beneficios.operation;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.regex.Pattern;
import org.springframework.http.CacheControl;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** O acesso é decidido antes daqui, na cadeia de segurança própria da rota ({@code SecurityConfiguration}). */
@RestController
public class OperationController {
    private static final String PROBLEM = "application/problem+json";
    private static final Pattern DAY = Pattern.compile("\\d{4}-\\d{2}-\\d{2}");

    private final OperationAggregateService aggregates;

    public OperationController(OperationAggregateService aggregates) { this.aggregates = aggregates; }

    @GetMapping("/operacao/agregados")
    @Operation(operationId = "operationAggregates",
            summary = "Contagens de tentativas por estabelecimento e hora fechada, com supressão de 1 a 4 eventos",
            parameters = @Parameter(name = OperationToken.HEADER, in = ParameterIn.HEADER, required = true,
                    description = "Token de serviço; JWT de usuário não dá acesso"))
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "Janelas de uma hora do dia pedido"),
            @ApiResponse(responseCode = "400", description = "Dia ausente ou inválido",
                    content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ProblemDetail.class))),
            @ApiResponse(responseCode = "401", description = "Token de serviço ausente ou inválido",
                    content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ProblemDetail.class))),
            @ApiResponse(responseCode = "404", description = "Rota desligada (sem token configurado)",
                    content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ProblemDetail.class)))})
    public ResponseEntity<OperationDay> aggregates(
            @Parameter(description = "Dia civil em America/Sao_Paulo (AAAA-MM-DD)", required = true)
            @RequestParam(name = "dia", required = false) String day) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(aggregates.day(parse(day)));
    }

    private static LocalDate parse(String day) {
        if (day == null || !DAY.matcher(day).matches()) throw new InvalidOperationDayException();
        try {
            return LocalDate.parse(day);
        } catch (DateTimeParseException exception) {
            throw new InvalidOperationDayException();
        }
    }
}
