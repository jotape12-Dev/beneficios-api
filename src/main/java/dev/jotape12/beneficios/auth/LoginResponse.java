package dev.jotape12.beneficios.auth;

import java.time.Instant;

/** Campos de login mantidos; refreshToken e refreshExpiresAt foram apenas adicionados. */
public record LoginResponse(String accessToken, String tokenType, Instant expiresAt,
        String refreshToken, Instant refreshExpiresAt) {
    @Override
    public String toString() {
        return "LoginResponse[accessToken=<redacted>, tokenType=" + tokenType + ", expiresAt=" + expiresAt
                + ", refreshToken=<redacted>, refreshExpiresAt=" + refreshExpiresAt + "]";
    }
}
