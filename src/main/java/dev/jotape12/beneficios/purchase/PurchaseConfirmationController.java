package dev.jotape12.beneficios.purchase;

import jakarta.validation.Valid;
import java.util.UUID;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/compras")
public class PurchaseConfirmationController {
    private final PendingPurchaseService service;

    public PurchaseConfirmationController(PendingPurchaseService service) { this.service = service; }

    @PostMapping("/{id}/confirmar")
    @PreAuthorize("hasRole('ESTABELECIMENTO')")
    public ResponseEntity<String> confirm(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id,
            @Valid @RequestBody ConfirmPurchaseRequest request) {
        UUID establishmentId = UUID.fromString(jwt.getClaimAsString("uid"));
        PurchaseResponse response = service.confirm(establishmentId, id, request.codigo());
        return ResponseEntity.status(response.status()).contentType(MediaType.APPLICATION_JSON).body(response.body());
    }
}
