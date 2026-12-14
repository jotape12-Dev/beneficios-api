package dev.jotape12.beneficios.purchase;

import java.util.UUID;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/compras")
public class ReversalController {
    private final ReversalService service;

    public ReversalController(ReversalService service) {
        this.service = service;
    }

    @PostMapping("/{id}/estorno")
    @PreAuthorize("hasRole('ESTABELECIMENTO')")
    public ResponseEntity<String> reverse(@AuthenticationPrincipal Jwt jwt, @PathVariable("id") long purchaseId) {
        UUID establishmentId = UUID.fromString(jwt.getClaimAsString("uid"));
        ReversalResponse response = service.reverse(establishmentId, purchaseId);
        return ResponseEntity.status(response.status()).contentType(MediaType.APPLICATION_JSON).body(response.body());
    }
}
