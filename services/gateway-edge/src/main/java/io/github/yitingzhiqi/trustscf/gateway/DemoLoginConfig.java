package io.github.yitingzhiqi.trustscf.gateway;

import io.github.yitingzhiqi.trustscf.common.core.error.CommonErrorCode;
import io.github.yitingzhiqi.trustscf.common.core.error.ErrorCode;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.web.reactive.function.server.RequestPredicates;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;

/**
 * Demo login (T601, ADR-0010 "补充：演示登录"): {@code POST /auth/demo/token} with
 * {@code {"persona":"BUYER"}} returns a short-lived token for that fixed demo identity, signed with
 * the gateway's own key so it passes the normal checks on {@code /api/**}. Registered only when
 * {@code trustscf.gateway.demo-login.enabled=true}: anyone who can reach the gateway then gets every
 * persona, so it belongs in throwaway demo environments only. Not rate-limited (it is not an
 * {@code /api/**} route) and never logs a token.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnBooleanProperty(DemoLoginProperties.ENABLED)
class DemoLoginConfig {

    static final String PATH = "/auth/demo/token";

    private static final Logger log = LoggerFactory.getLogger(DemoLoginConfig.class);

    @Bean
    DemoTokenIssuer demoTokenIssuer(GatewayEdgeProperties gateway, DemoLoginProperties demo) {
        validate(demo);
        log.warn("demo login is enabled; never enable it outside a throwaway environment");
        var jwt = gateway.jwt();
        var encoder = NimbusJwtEncoder.withSecretKey(SecurityConfig.hmacKey(jwt)).algorithm(MacAlgorithm.HS256).build();
        return new DemoTokenIssuer(encoder, jwt.issuer(), jwt.audience(), demo, Clock.systemUTC());
    }

    @Bean
    RouterFunction<ServerResponse> demoLoginRoute(DemoTokenIssuer issuer) {
        return RouterFunctions.route()
                .POST(PATH, request -> token(request, issuer))
                .route(RequestPredicates.path(PATH), request -> problem(request, CommonErrorCode.METHOD_NOT_ALLOWED))
                .build();
    }

    /** Refuses to start on a persona the gateway itself would reject, or on a long-lived token. */
    static void validate(DemoLoginProperties demo) {
        if (demo.ttl() == null || demo.ttl().isNegative() || demo.ttl().isZero()
                || demo.ttl().compareTo(DemoLoginProperties.MAX_TTL) > 0) {
            throw new IllegalStateException("trustscf.gateway.demo-login.ttl must be > 0 and at most 15 minutes");
        }
        if (demo.personas().isEmpty()) {
            throw new IllegalStateException("trustscf.gateway.demo-login.personas is empty");
        }
        demo.personas().forEach((name, persona) -> {
            if (!SecurityConfig.ROLE.matcher(name).matches()) {
                throw new IllegalStateException("demo persona name must match " + SecurityConfig.ROLE + ": " + name);
            }
            if (persona == null || persona.callerId() == null
                    || !SecurityConfig.CALLER_ID.matcher(persona.callerId()).matches()) {
                throw new IllegalStateException("demo persona " + name + ": caller-id must match "
                        + SecurityConfig.CALLER_ID);
            }
            if (persona.roles().size() > SecurityConfig.MAX_ROLES
                    || !persona.roles().stream().allMatch(r -> r != null && SecurityConfig.ROLE.matcher(r).matches())) {
                throw new IllegalStateException("demo persona " + name + ": at most " + SecurityConfig.MAX_ROLES
                        + " roles, each matching " + SecurityConfig.ROLE);
            }
        });
    }

    private static Mono<ServerResponse> token(ServerRequest request, DemoTokenIssuer issuer) {
        return request.bodyToMono(TokenRequest.class)
                .map(body -> issuer.issue(body.persona()))
                // An unreadable body (not JSON, wrong content type) is answered like an unknown persona.
                .onErrorResume(e -> Mono.empty())
                .flatMap(token -> ServerResponse.ok()
                        .header(HttpHeaders.CACHE_CONTROL, "no-store")
                        .contentType(MediaType.APPLICATION_JSON)
                        .bodyValue(token))
                .switchIfEmpty(Mono.defer(() -> problem(request, CommonErrorCode.BAD_REQUEST)));
    }

    private static Mono<ServerResponse> problem(ServerRequest request, ErrorCode error) {
        // Never echo the input back.
        return ServerResponse.status(HttpStatus.valueOf(error.httpStatus()))
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .bodyValue(ProblemResponses.body(error, RequestIdWebFilter.current(request.exchange())));
    }

    /** Request body; anything other than a known persona name is a 400. */
    record TokenRequest(String persona) {
    }

    /** Response body, shaped like an OAuth 2.0 token response plus the identity it carries. */
    record TokenResponse(String accessToken, String tokenType, long expiresIn, String callerId, List<String> roles) {
    }

    /** Mints the tokens; {@link #issue} returns null for an unknown persona. */
    static final class DemoTokenIssuer {

        private final JwtEncoder encoder;
        private final String issuer;
        private final String audience;
        private final DemoLoginProperties demo;
        private final Clock clock;
        private final Map<String, DemoLoginProperties.Persona> personas;

        DemoTokenIssuer(JwtEncoder encoder, String issuer, String audience, DemoLoginProperties demo, Clock clock) {
            this.encoder = encoder;
            this.issuer = issuer;
            this.audience = audience;
            this.demo = demo;
            this.clock = clock;
            this.personas = new LinkedHashMap<>(demo.personas());
        }

        TokenResponse issue(String personaName) {
            var persona = personaName == null ? null : personas.get(personaName);
            if (persona == null) {
                return null;
            }
            var now = clock.instant();
            var claims = JwtClaimsSet.builder()
                    .issuer(issuer)
                    .audience(List.of(audience))
                    .subject(persona.callerId())
                    .issuedAt(now)
                    .expiresAt(now.plus(demo.ttl()));
            if (!persona.roles().isEmpty()) {
                claims.claim(SecurityConfig.ROLES_CLAIM, persona.roles());
            }
            var header = JwsHeader.with(MacAlgorithm.HS256).type("JWT").build();
            var token = encoder.encode(JwtEncoderParameters.from(header, claims.build())).getTokenValue();
            return new TokenResponse(token, "Bearer", demo.ttl().toSeconds(), persona.callerId(), persona.roles());
        }
    }
}
