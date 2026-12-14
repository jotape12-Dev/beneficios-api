package dev.jotape12.beneficios.purchase;

import jakarta.validation.Valid;
import java.util.UUID;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/compras")
public class PurchaseController {
    private final PurchaseService service;

    public PurchaseController(PurchaseService service) { this.service = service; }

    @PostMapping
    @PreAuthorize("hasRole('ESTABELECIMENTO')")
    public ResponseEntity<String> purchase(@AuthenticationPrincipal Jwt jwt,
            @RequestHeader(value = "Idempotency-Key", required = false) String key,
            @Valid @RequestBody PurchaseRequest request) {
        UUID establishmentId = UUID.fromString(jwt.getClaimAsString("uid"));
        PurchaseResponse response = service.purchase(establishmentId, key, request);
        return ResponseEntity.status(response.status()).contentType(MediaType.APPLICATION_JSON).body(response.body());
    }
}
