package dev.jotape12.beneficios.config;

import dev.jotape12.beneficios.operation.OperationToken;
import dev.jotape12.beneficios.user.UserProfile;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.intercept.AuthorizationFilter;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.json.JsonMapper;

@Configuration
@EnableMethodSecurity
public class SecurityConfiguration {
    /** Cadeia só dos agregados: não lê JWT; decide pelo token de serviço antes de chegar ao controller. */
    @Bean
    @Order(1)
    SecurityFilterChain operationFilterChain(HttpSecurity http, JsonMapper jsonMapper, OperationToken token) throws Exception {
        return http.securityMatcher("/operacao/agregados")
                .csrf(csrf -> csrf.disable())
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .requestCache(cache -> cache.disable())
                .authorizeHttpRequests(requests -> requests.anyRequest().permitAll())
                .addFilterBefore(new OncePerRequestFilter() {
                    @Override
                    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                            FilterChain chain) throws ServletException, IOException {
                        if (!token.isConfigured()) {
                            writeProblem(jsonMapper, response, HttpStatus.NOT_FOUND, "Recurso não encontrado");
                        } else if (!token.matches(request.getHeader(OperationToken.HEADER))) {
                            writeProblem(jsonMapper, response, HttpStatus.UNAUTHORIZED, "Token de serviço ausente ou inválido");
                        } else {
                            chain.doFilter(request, response);
                        }
                    }
                }, AuthorizationFilter.class)
                .build();
    }

    @Bean
    SecurityFilterChain securityFilterChain(HttpSecurity http, JsonMapper jsonMapper) throws Exception {
        return http.csrf(csrf -> csrf.disable())
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .requestCache(cache -> cache.disable())
                .authorizeHttpRequests(requests -> requests
                        .dispatcherTypeMatchers(DispatcherType.ERROR).permitAll()
                        .requestMatchers("/auth/login", "/auth/refresh", "/auth/logout", "/health", "/v3/api-docs/**", "/swagger-ui/**", "/swagger-ui.html")
                        .permitAll()
                        .anyRequest().authenticated())
                .exceptionHandling(errors -> errors
                        .authenticationEntryPoint((request, response, exception) -> writeProblem(
                                jsonMapper, response, HttpStatus.UNAUTHORIZED, "Autenticação necessária"))
                        .accessDeniedHandler((request, response, exception) -> writeProblem(
                                jsonMapper, response, HttpStatus.FORBIDDEN, "Acesso negado")))
                .oauth2ResourceServer(resourceServer -> resourceServer
                        .bearerTokenResolver(bearerTokenResolver())
                        .authenticationEntryPoint((request, response, exception) -> writeProblem(
                                jsonMapper, response, HttpStatus.UNAUTHORIZED, "Token inválido ou expirado"))
                        .jwt(jwt -> jwt.jwtAuthenticationConverter(jwtAuthenticationConverter())))
                .build();
    }

    /**
     * POR DESENHO: /auth/** é público e NÃO lê o cabeçalho Authorization. Um Bearer expirado ou
     * inválido não pode impedir login/refresh/logout (o cliente com access vencido precisa renovar).
     * Guardado por RefreshTokenIntegrationTest.authRoutesIgnoreExpiredOrGarbageBearerHeader e
     * bearerOnOtherRoutesIsStillValidated.
     */
    static org.springframework.security.oauth2.server.resource.web.BearerTokenResolver bearerTokenResolver() {
        org.springframework.security.oauth2.server.resource.web.DefaultBearerTokenResolver delegate =
                new org.springframework.security.oauth2.server.resource.web.DefaultBearerTokenResolver();
        return request -> request.getRequestURI().startsWith("/auth/") ? null : delegate.resolve(request);
    }

    static JwtAuthenticationConverter jwtAuthenticationConverter() {
        JwtAuthenticationConverter converter = new JwtAuthenticationConverter();
        converter.setJwtGrantedAuthoritiesConverter(jwt -> {
            String profile = jwt.getClaimAsString("perfil");
            if (profile == null || profile.isBlank()) {
                return List.of();
            }
            try {
                return List.of(new SimpleGrantedAuthority("ROLE_" + UserProfile.valueOf(profile).name()));
            } catch (IllegalArgumentException exception) {
                return List.of();
            }
        });
        return converter;
    }

    private static void writeProblem(JsonMapper jsonMapper,
            jakarta.servlet.http.HttpServletResponse response,
            HttpStatus status,
            String detail) throws IOException {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(status, detail);
        problem.setTitle(status.getReasonPhrase());
        response.setStatus(status.value());
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        jsonMapper.writeValue(response.getWriter(), problem);
    }

    @Bean
    PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }
}
