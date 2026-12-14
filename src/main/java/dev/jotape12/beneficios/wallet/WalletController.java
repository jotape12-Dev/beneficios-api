package dev.jotape12.beneficios.wallet;

import jakarta.validation.Valid;
import java.util.List;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/carteiras")
public class WalletController {
    private final WalletService wallets;

    public WalletController(WalletService wallets) {
        this.wallets = wallets;
    }

    @PostMapping("/{id}/creditos")
    @PreAuthorize("hasRole('RH')")
    public ResponseEntity<CreditReceipt> credit(@PathVariable UUID id, @Valid @RequestBody CreditRequest request) {
        CreditReceipt receipt = wallets.credit(id, request.valorCentavos());
        return ResponseEntity.status(201).body(receipt);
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
