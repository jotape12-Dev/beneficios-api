package dev.jotape12.beneficios.health;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import java.nio.charset.StandardCharsets;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class HealthController {
    private final DatabaseProbe database;

    public HealthController(DatabaseProbe database) {
        this.database = database;
    }

    public record Health(String status) { }

    @GetMapping("/health")
    @Operation(operationId = "health", summary = "Informa se a API responde e alcança o banco, sem detalhes")
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "API e banco disponíveis",
                    content = @Content(mediaType = "application/json", schema = @Schema(implementation = Health.class))),
            @ApiResponse(responseCode = "503", description = "Banco indisponível ou sem resposta em 2 s",
                    content = @Content(mediaType = "application/problem+json",
                            schema = @Schema(implementation = ProblemDetail.class)))})
    public ResponseEntity<Object> health() {
        if (database.isUp()) {
            return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON).body(new Health("UP"));
        }
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.SERVICE_UNAVAILABLE, "Serviço indisponível");
        problem.setTitle(HttpStatus.SERVICE_UNAVAILABLE.getReasonPhrase());
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).cacheControl(CacheControl.noStore())
                .contentType(new MediaType(MediaType.APPLICATION_PROBLEM_JSON, StandardCharsets.UTF_8)).body(problem);
    }
}
