package dev.jotape12.beneficios.auth;

import dev.jotape12.beneficios.user.AppUser;
import dev.jotape12.beneficios.user.AppUserRepository;
import java.time.Duration;
import java.time.Instant;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.stereotype.Service;

@Service
public class AuthService {
    private final AppUserRepository users;
    private final PasswordEncoder passwordEncoder;
    private final JwtEncoder jwtEncoder;
    private final RefreshTokenService refreshTokens;
    private final Duration accessTtl;

    public AuthService(AppUserRepository users, PasswordEncoder passwordEncoder, JwtEncoder jwtEncoder,
            RefreshTokenService refreshTokens,
            @Value("${app.jwt.access-ttl:PT15M}") Duration accessTtl) {
        this.users = users;
        this.passwordEncoder = passwordEncoder;
        this.jwtEncoder = jwtEncoder;
        this.refreshTokens = refreshTokens;
        this.accessTtl = accessTtl;
    }

    public LoginResponse login(LoginRequest request) {
        AppUser user = users.findByUsername(request.username())
                .filter(AppUser::isEnabled)
                .filter(found -> passwordEncoder.matches(request.password(), found.getPasswordHash()))
                .orElseThrow(InvalidCredentialsException::new);
        RefreshTokenService.Issued refresh = refreshTokens.issueForLogin(user.getId());
        return response(user.getId(), user.getUsername(), user.getProfile().name(),
                refresh.token(), refresh.expiresAt());
    }

    /** Sem @Transactional: a rotação confirma (commit) antes de qualquer exceção ser lançada (D1). */
    public LoginResponse refresh(RefreshTokenRequest request) {
        RefreshTokenService.Rotation rotation = refreshTokens.rotate(request.refreshToken());
        if (rotation instanceof RefreshTokenService.Rotated rotated) {
            return response(rotated.userId(), rotated.username(), rotated.profile().name(),
                    rotated.refreshToken(), rotated.refreshExpiresAt());
        }
        throw new InvalidRefreshTokenException();
    }

    public void logout(RefreshTokenRequest request) {
        refreshTokens.logout(request.refreshToken());
    }

    private LoginResponse response(java.util.UUID userId, String username, String profile,
            String refreshToken, Instant refreshExpiresAt) {
        Instant now = Instant.now(); // access JWT no relógio do sistema (o Clock injetado é só do refresh/OTP)
        Instant expiresAt = now.plus(accessTtl);
        JwtClaimsSet claims = JwtClaimsSet.builder()
                .issuer("beneficios-api").issuedAt(now).expiresAt(expiresAt)
                .subject(username)
                .claim("perfil", profile)
                .claim("uid", userId.toString()).build();
        String token = jwtEncoder.encode(JwtEncoderParameters.from(
                JwsHeader.with(MacAlgorithm.HS256).build(), claims)).getTokenValue();
        return new LoginResponse(token, "Bearer", expiresAt, refreshToken, refreshExpiresAt);
    }
}
