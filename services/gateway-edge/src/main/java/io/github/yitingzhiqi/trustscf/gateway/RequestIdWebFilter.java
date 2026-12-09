package io.github.yitingzhiqi.trustscf.gateway;

import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.core.Ordered;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

/**
 * Reactive counterpart of common-web's {@code RequestIdFilter}: keeps a well-formed incoming
 * {@code X-Request-Id}, otherwise generates one, and forwards it to the upstream service, the
 * response and the access log. Runs before Spring Security so even 401 answers carry the id.
 */
public class RequestIdWebFilter implements WebFilter, Ordered {

    public static final String HEADER = "X-Request-Id";
    public static final String ATTRIBUTE = RequestIdWebFilter.class.getName() + ".requestId";

    /** Same rule as common-web: only short, plain ids are trusted; anything else could be log injection. */
    private static final Pattern VALID = Pattern.compile("[A-Za-z0-9._-]{1,64}");

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        var incoming = exchange.getRequest().getHeaders().getFirst(HEADER);
        var requestId = incoming != null && VALID.matcher(incoming).matches() ? incoming : UUID.randomUUID().toString();
        exchange.getAttributes().put(ATTRIBUTE, requestId);
        exchange.getResponse().getHeaders().set(HEADER, requestId);
        var request = exchange.getRequest().mutate().headers(h -> h.set(HEADER, requestId)).build();
        return chain.filter(exchange.mutate().request(request).build());
    }

    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE + 10;
    }

    /** The id of this exchange, or {@code null} if the filter has not run. */
    public static String current(ServerWebExchange exchange) {
        return exchange.getAttribute(ATTRIBUTE);
    }
}
