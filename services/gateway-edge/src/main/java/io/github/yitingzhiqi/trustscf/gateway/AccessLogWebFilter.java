package io.github.yitingzhiqi.trustscf.gateway;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.core.Ordered;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

/**
 * One structured line per request. It records an allow-list of fields only: method, path without
 * the query string, status, route, caller, request id, trace id and duration. Headers, query strings and
 * bodies are never logged, so bearer tokens, cookies and API keys cannot leak through it.
 */
public class AccessLogWebFilter implements WebFilter, Ordered {

    private static final Logger log = LoggerFactory.getLogger("trustscf.gateway.access");

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        var start = System.nanoTime();
        return chain.filter(exchange).doFinally(signal -> {
            var status = exchange.getResponse().getStatusCode();
            Route route = exchange.getAttribute(ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR);
            var entry = log.atInfo()
                    .addKeyValue("http.request.method", exchange.getRequest().getMethod().name())
                    .addKeyValue("url.path", exchange.getRequest().getPath().value())
                    .addKeyValue("http.response.status_code", status == null ? 0 : status.value())
                    .addKeyValue("route", route == null ? "-" : route.getId())
                    .addKeyValue("caller", CallerHeadersGlobalFilter.caller(exchange))
                    .addKeyValue("requestId", RequestIdWebFilter.current(exchange))
                    .addKeyValue("durationMs", (System.nanoTime() - start) / 1_000_000);
            // From the request id a caller reports to the trace (ADR-0038). Reactive code has no MDC to do this;
            // if one is set after all, a second "traceId" member would break the JSON line (T502).
            var traceId = TraceBoundary.traceId(exchange);
            if (traceId != null && MDC.get("traceId") == null) {
                entry = entry.addKeyValue("traceId", traceId);
            }
            entry.log("access");
        });
    }

    @Override
    public int getOrder() {
        // Right after the request id, before security, so rejected requests are logged too.
        return Ordered.HIGHEST_PRECEDENCE + 20;
    }
}
