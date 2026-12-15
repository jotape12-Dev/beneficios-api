package dev.jotape12.beneficios.purchase;

import java.util.List;
import java.util.UUID;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/carteiras/me/confirmacoes")
public class ConfirmationController {
    private final PendingPurchaseService service;

    public ConfirmationController(PendingPurchaseService service) { this.service = service; }

    @GetMapping
    @PreAuthorize("hasRole('COLABORADOR')")
    public List<ConfirmationView> list(@AuthenticationPrincipal Jwt jwt) {
        UUID collaboratorId = UUID.fromString(jwt.getClaimAsString("uid"));
        return service.listForCollaborator(collaboratorId);
    }
}
