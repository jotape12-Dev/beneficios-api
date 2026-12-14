package dev.jotape12.beneficios.auth;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@TestConfiguration(proxyBeanMethods = false)
@EnableMethodSecurity
class TestAuthorizationConfiguration {
    @RestController
    static class TestAuthorizationController {
        @GetMapping("/test-authorized/colaborador")
        @PreAuthorize("hasRole('COLABORADOR')")
        String colaborador() { return "ok"; }

        @GetMapping("/test-authorized/rh")
        @PreAuthorize("hasRole('RH')")
        String rh() { return "ok"; }
    }
}
