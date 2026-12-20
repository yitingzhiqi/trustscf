package io.github.yitingzhiqi.trustscf.gateway;

import java.util.Base64;
import java.util.regex.Pattern;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.web.server.ServerHttpSecurity;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimNames;
import org.springframework.security.oauth2.jwt.JwtClaimValidator;
import org.springframework.security.oauth2.jwt.JwtIssuerValidator;
import org.springframework.security.oauth2.jwt.JwtTimestampValidator;
import org.springframework.security.oauth2.jwt.NimbusReactiveJwtDecoder;
import org.springframework.security.oauth2.jwt.ReactiveJwtDecoder;
import org.springframework.security.web.server.SecurityWebFilterChain;
import org.springframework.security.web.server.context.NoOpServerSecurityContextRepository;

/**
 * Authentication at the edge (ADR-010): every {@code /api/**} call needs a bearer JWT signed with
 * HS256, issued for this platform ({@code iss}, {@code aud}), not expired, with a well-formed
 * subject (the caller id) and, if present, well-formed {@code roles}. Health probes stay open;
 * everything else is denied.
 */
@Configuration(proxyBeanMethods = false)
class SecurityConfig {

    /**
     * The caller id ends up in a Redis key, a header and logs: keep it short and plain. It must be
     * able to name every scf-core party id ({@code [A-Za-z0-9][A-Za-z0-9:._-]*}, at most 64), because
     * scf-core authorizes by comparing the two (T112), hence the colon.
     */
    static final Pattern CALLER_ID = Pattern.compile("[A-Za-z0-9:._-]{1,64}");

    /** Optional {@code roles} claim: a short list of upper-case role names, forwarded as-is. */
    static final String ROLES_CLAIM = "roles";
    static final Pattern ROLE = Pattern.compile("[A-Z][A-Z0-9_]{0,31}");
    static final int MAX_ROLES = 8;

    private static final int MIN_KEY_BYTES = 32;

    @Bean
    SecurityWebFilterChain securityWebFilterChain(ServerHttpSecurity http,
            @Value("${" + DemoLoginProperties.ENABLED + ":false}") boolean demoLogin) {
        return http
                .csrf(ServerHttpSecurity.CsrfSpec::disable)
                .httpBasic(ServerHttpSecurity.HttpBasicSpec::disable)
                .formLogin(ServerHttpSecurity.FormLoginSpec::disable)
                .logout(ServerHttpSecurity.LogoutSpec::disable)
                .requestCache(ServerHttpSecurity.RequestCacheSpec::disable)
                // Stateless: no session, every request carries its own token.
                .securityContextRepository(NoOpServerSecurityContextRepository.getInstance())
                .authorizeExchange(exchanges -> {
                    if (demoLogin) {
                        // Throwaway demo environments only (ADR-0010, T601): mints tokens without credentials.
                        exchanges.pathMatchers(DemoLoginConfig.PATH).permitAll();
                    }
                    exchanges
                            .pathMatchers(HttpMethod.GET, "/livez", "/readyz", "/actuator/health", "/actuator/health/**",
                                    "/actuator/info").permitAll()
                            // Service-to-service endpoints are never exposed, even to valid tokens.
                            .pathMatchers("/api/*/internal/**").denyAll()
                            .pathMatchers("/api/**").authenticated()
                            .anyExchange().denyAll();
                })
                .oauth2ResourceServer(oauth2 -> oauth2
                        .jwt(jwt -> { })
                        .authenticationEntryPoint(ProblemResponses.unauthorized())
                        .accessDeniedHandler(ProblemResponses.forbidden()))
                .exceptionHandling(e -> e
                        .authenticationEntryPoint(ProblemResponses.unauthorized())
                        .accessDeniedHandler(ProblemResponses.forbidden()))
                .build();
    }

    @Bean
    ReactiveJwtDecoder jwtDecoder(GatewayEdgeProperties properties) {
        var jwt = properties.jwt();
        var decoder = NimbusReactiveJwtDecoder.withSecretKey(hmacKey(jwt))
                .macAlgorithm(MacAlgorithm.HS256)
                .build();
        decoder.setJwtValidator(validator(jwt));
        return decoder;
    }

    /**
     * The HS256 key from {@code GATEWAY_JWT_SECRET}, shared by the decoder and the demo login
     * (T601). Missing, non-Base64 or shorter than 256 bits stops startup.
     */
    static SecretKeySpec hmacKey(GatewayEdgeProperties.Jwt jwt) {
        if (jwt == null || jwt.secret() == null || jwt.secret().isBlank()) {
            throw new IllegalStateException("trustscf.gateway.jwt.secret (GATEWAY_JWT_SECRET) is not set");
        }
        byte[] key;
        try {
            key = Base64.getDecoder().decode(jwt.secret().trim());
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("trustscf.gateway.jwt.secret must be Base64", e);
        }
        if (key.length < MIN_KEY_BYTES) {
            throw new IllegalStateException("trustscf.gateway.jwt.secret must decode to at least 256 bits for HS256");
        }
        return new SecretKeySpec(key, "HmacSHA256");
    }

    static OAuth2TokenValidator<Jwt> validator(GatewayEdgeProperties.Jwt jwt) {
        OAuth2TokenValidator<Jwt> expiresRequired = token -> token.getExpiresAt() != null
                ? OAuth2TokenValidatorResult.success()
                : OAuth2TokenValidatorResult.failure(new OAuth2Error("invalid_token", "exp is required", null));
        OAuth2TokenValidator<Jwt> audience = new JwtClaimValidator<java.util.List<String>>(JwtClaimNames.AUD,
                aud -> aud != null && aud.contains(jwt.audience()));
        OAuth2TokenValidator<Jwt> subject = new JwtClaimValidator<String>(JwtClaimNames.SUB,
                sub -> sub != null && CALLER_ID.matcher(sub).matches());
        return new DelegatingOAuth2TokenValidator<>(
                new JwtTimestampValidator(jwt.clockSkew()),
                expiresRequired,
                new JwtIssuerValidator(jwt.issuer()),
                audience,
                subject,
                SecurityConfig::validRoles);
    }

    /**
     * The gateway does not decide what a role may do (each service does, ADR-0010), but it only
     * forwards role names that are safe in a header: absent, or a list of at most
     * {@value #MAX_ROLES} names matching {@link #ROLE}. Anything else rejects the whole token.
     */
    private static OAuth2TokenValidatorResult validRoles(Jwt token) {
        if (!token.hasClaim(ROLES_CLAIM)) {
            return OAuth2TokenValidatorResult.success();
        }
        boolean ok = token.getClaim(ROLES_CLAIM) instanceof java.util.List<?> roles
                && roles.size() <= MAX_ROLES
                && roles.stream().allMatch(r -> r instanceof String s && ROLE.matcher(s).matches());
        return ok ? OAuth2TokenValidatorResult.success()
                : OAuth2TokenValidatorResult.failure(new OAuth2Error("invalid_token", "roles is malformed", null));
    }
}
