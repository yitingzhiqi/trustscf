package io.github.yitingzhiqi.trustscf.gateway;

import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import java.util.List;
import java.util.TreeSet;
import org.springframework.http.HttpHeaders;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

/**
 * Rewrites identity headers before a request leaves the gateway:
 * <ul>
 *   <li>removes {@code Authorization} and {@code Cookie}, so the caller's credentials never reach
 *       (or get logged by) an upstream service;</li>
 *   <li>replaces any client-sent {@code X-Caller-Id} with the verified JWT subject, so callers
 *       cannot impersonate each other;</li>
 *   <li>replaces any client-sent {@code X-Caller-Roles} with the verified {@code roles} claim
 *       (sorted, de-duplicated, comma-separated), or drops it when the token has none.</li>
 * </ul>
 * The gateway only vouches for the roles; each service decides what a role may do (ADR-0010).
 * Upstream services are not reachable from the internet (ADR-005) and trust this header.
 */
public class CallerHeadersGlobalFilter implements GlobalFilter, Ordered {

    public static final String CALLER_HEADER = "X-Caller-Id";
    public static final String ROLES_HEADER = "X-Caller-Roles";
    static final String ATTRIBUTE = CallerHeadersGlobalFilter.class.getName() + ".caller";

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        return exchange.getPrincipal()
                .map(principal -> new Identity(
                        principal instanceof Authentication a ? a.getName() : principal.getName(), roles(principal)))
                .defaultIfEmpty(new Identity("", ""))
                .flatMap(identity -> {
                    String caller = identity.caller();
                    if (!caller.isEmpty()) {
                        exchange.getAttributes().put(ATTRIBUTE, caller);
                    }
                    var request = exchange.getRequest().mutate().headers(h -> {
                        h.remove(HttpHeaders.AUTHORIZATION);
                        h.remove(HttpHeaders.COOKIE);
                        h.remove(CALLER_HEADER);
                        h.remove(ROLES_HEADER);
                        if (!caller.isEmpty()) {
                            h.set(CALLER_HEADER, caller);
                            if (!identity.roles().isEmpty()) {
                                h.set(ROLES_HEADER, identity.roles());
                            }
                        }
                    }).build();
                    return chain.filter(exchange.mutate().request(request).build());
                });
    }

    private record Identity(String caller, String roles) {
    }

    /** The verified {@code roles} claim as a header value; {@link SecurityConfig} checked its shape. */
    private static String roles(Object principal) {
        if (principal instanceof JwtAuthenticationToken jwt) {
            List<String> roles = jwt.getToken().getClaimAsStringList(SecurityConfig.ROLES_CLAIM);
            if (roles != null) {
                return String.join(",", new TreeSet<>(roles));
            }
        }
        return "";
    }

    @Override
    public int getOrder() {
        // Before the routing filters that send the request upstream.
        return 0;
    }

    /** The authenticated caller of this exchange, or {@code "-"} when none. */
    static String caller(ServerWebExchange exchange) {
        String caller = exchange.getAttribute(ATTRIBUTE);
        return caller == null ? "-" : caller;
    }
}
