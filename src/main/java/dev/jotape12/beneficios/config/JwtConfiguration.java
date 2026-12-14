package dev.jotape12.beneficios.config;

import com.nimbusds.jose.jwk.source.ImmutableSecret;
import dev.jotape12.beneficios.user.UserProfile;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.convert.converter.Converter;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.BadJwtException;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtIssuerValidator;
import org.springframework.security.oauth2.jwt.JwtTimestampValidator;
import org.springframework.security.oauth2.jwt.MappedJwtClaimSetConverter;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;

@Configuration
public class JwtConfiguration {
    @Bean
    SecretKey jwtSecretKey(@Value("${app.jwt.secret}") String secret) {
        byte[] bytes = secret.getBytes(StandardCharsets.UTF_8);
        if (secret.isBlank() || bytes.length < 32) {
            throw new IllegalStateException("JWT_SECRET deve ser não vazio e conter pelo menos 32 bytes UTF-8");
        }
        return new SecretKeySpec(bytes, "HmacSHA256");
    }

    @Bean
    JwtEncoder jwtEncoder(SecretKey jwtSecretKey) {
        return new NimbusJwtEncoder(new ImmutableSecret<>(jwtSecretKey));
    }

    @Bean
    JwtDecoder jwtDecoder(SecretKey jwtSecretKey) {
        NimbusJwtDecoder decoder = NimbusJwtDecoder.withSecretKey(jwtSecretKey)
                .macAlgorithm(MacAlgorithm.HS256)
                .build();

        decoder.setClaimSetConverter(validateRawClaimsThenApplyDefaults());
        decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(
                new JwtTimestampValidator(Duration.ZERO),
                new JwtIssuerValidator("beneficios-api"),
                requiredStandardClaims()));
        return decoder;
    }

    private static Converter<Map<String, Object>, Map<String, Object>> validateRawClaimsThenApplyDefaults() {
        MappedJwtClaimSetConverter defaults = MappedJwtClaimSetConverter.withDefaults(Map.of());
        return claims -> {
            if (claims == null || claims.get("exp") == null || claims.get("iat") == null) {
                throw new BadJwtException("Claims exp e iat são obrigatórias e não nulas");
            }
            Object profileClaim = claims.get("perfil");
            if (!(profileClaim instanceof String profile) || profile.isBlank()) {
                throw new BadJwtException("Claim perfil inválida");
            }
            try {
                UserProfile.valueOf(profile);
            } catch (IllegalArgumentException exception) {
                throw new BadJwtException("Claim perfil inválida", exception);
            }
            Object uidClaim = claims.get("uid");
            if (!(uidClaim instanceof String uid)) {
                throw new BadJwtException("Claim uid inválida");
            }
            try {
                if (!UUID.fromString(uid).toString().equalsIgnoreCase(uid)) {
                    throw new BadJwtException("Claim uid inválida");
                }
            } catch (IllegalArgumentException exception) {
                throw new BadJwtException("Claim uid inválida", exception);
            }
            return defaults.convert(claims);
        };
    }

    private static OAuth2TokenValidator<Jwt> requiredStandardClaims() {
        return jwt -> jwt.getExpiresAt() == null || jwt.getIssuedAt() == null
                ? OAuth2TokenValidatorResult.failure(new OAuth2Error(
                        "invalid_token", "Claims exp e iat são obrigatórias", null))
                : OAuth2TokenValidatorResult.success();
    }
}
