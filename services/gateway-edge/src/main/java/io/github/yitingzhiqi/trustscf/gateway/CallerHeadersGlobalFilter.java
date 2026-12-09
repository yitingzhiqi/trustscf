package io.github.yitingzhiqi.trustscf.gateway;

import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.http.HttpHeaders;
import org.springframework.security.core.Authentication;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

/**
 * Rewrites identity headers before a request leaves the gateway:
 * <ul>
 *   <li>removes {@code Authorization} and {@code Cookie}, so the caller's credentials never reach
 *       (or get logged by) an upstream service;</li>
 *   <li>replaces any client-sent {@code X-Caller-Id} with the verified JWT subject, so callers
 *       cannot impersonate each other.</li>
 * </ul>
 * Upstream services are not reachable from the internet (ADR-005) and trust this header.
 */
public class CallerHeadersGlobalFilter implements GlobalFilter, Ordered {

    public static final String CALLER_HEADER = "X-Caller-Id";
    static final String ATTRIBUTE = CallerHeadersGlobalFilter.class.getName() + ".caller";

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        return exchange.getPrincipal()
                .map(principal -> principal instanceof Authentication a ? a.getName() : principal.getName())
                .defaultIfEmpty("")
                .flatMap(caller -> {
                    if (!caller.isEmpty()) {
                        exchange.getAttributes().put(ATTRIBUTE, caller);
                    }
                    var request = exchange.getRequest().mutate().headers(h -> {
                        h.remove(HttpHeaders.AUTHORIZATION);
                        h.remove(HttpHeaders.COOKIE);
                        h.remove(CALLER_HEADER);
                        if (!caller.isEmpty()) {
                            h.set(CALLER_HEADER, caller);
                        }
                    }).build();
                    return chain.filter(exchange.mutate().request(request).build());
                });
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
