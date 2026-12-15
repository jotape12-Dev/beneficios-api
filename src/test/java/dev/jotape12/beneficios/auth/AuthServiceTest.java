package dev.jotape12.beneficios.auth;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import dev.jotape12.beneficios.user.AppUserRepository;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoder;

class AuthServiceTest {
    private final AppUserRepository users = mock(AppUserRepository.class);
    private final PasswordEncoder passwordEncoder = mock(PasswordEncoder.class);
    private final JwtEncoder jwtEncoder = mock(JwtEncoder.class);
    private final AuthService service = new AuthService(users, passwordEncoder, jwtEncoder,
            mock(RefreshTokenService.class), java.time.Duration.ofMinutes(15));

    @Test
    void unknownUsernameFailsWithoutAttemptingPasswordMatchOrTokenGeneration() {
        when(users.findByUsername("missing@example.invalid")).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.login(new LoginRequest("missing@example.invalid", "fake-password")))
                .isInstanceOf(InvalidCredentialsException.class);

        verifyNoInteractions(passwordEncoder, jwtEncoder);
    }
}
