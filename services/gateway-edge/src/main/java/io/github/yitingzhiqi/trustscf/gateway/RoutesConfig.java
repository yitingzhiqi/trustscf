package io.github.yitingzhiqi.trustscf.gateway;

import org.springframework.cloud.gateway.filter.ratelimit.KeyResolver;
import org.springframework.cloud.gateway.filter.ratelimit.RateLimiter;
import org.springframework.cloud.gateway.filter.ratelimit.RedisRateLimiter;
import org.springframework.cloud.gateway.route.RouteLocator;
import org.springframework.cloud.gateway.route.builder.RouteLocatorBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;

/**
 * Public routes and the per-caller rate limit. Each entry of {@code trustscf.gateway.routes}
 * becomes one route; the path is forwarded unchanged, so a service owns its public prefix
 * (for example scf-core serves {@code /api/scf/**}). A route may be limited to some HTTP methods.
 */
@Configuration(proxyBeanMethods = false)
class RoutesConfig {

    @Bean
    RouteLocator publicRoutes(RouteLocatorBuilder builder, GatewayEdgeProperties properties,
            RateLimiter<?> rateLimiter, KeyResolver callerKeyResolver) {
        var routes = builder.routes();
        properties.routes().forEach((id, route) -> routes.route(id, spec -> (route.methods().isEmpty()
                ? spec.path(route.path())
                : spec.path(route.path()).and().method(route.methods().toArray(HttpMethod[]::new)))
                .filters(f -> f.requestRateLimiter(c -> c
                        .setRateLimiter(rateLimiter)
                        .setKeyResolver(callerKeyResolver)
                        // Throw instead of answering an empty 429, so GatewayErrorHandler writes the
                        // platform error body (COMMON.TOO_MANY_REQUESTS + requestId).
                        .setThrowOnLimit(true)))
                .uri(route.uri())));
        return routes.build();
    }

    /**
     * Token bucket per caller in Redis (Spring Cloud Gateway's Lua script, atomic on the Redis
     * side), shared by all gateway replicas. Spring Cloud Gateway keys the bucket by route and
     * caller ({@code request_rate_limiter.{<route>.<prefix>:caller:<sub>}.tokens}), so each caller
     * has its own budget per upstream service. Over the limit the request gets 429 and never
     * reaches the upstream service.
     */
    @Bean
    RedisRateLimiter callerRateLimiter(GatewayEdgeProperties properties) {
        var limit = properties.rateLimit();
        return new RedisRateLimiter(limit.replenishRate(), limit.burstCapacity(), 1);
    }

    /** Rate-limit key: the verified JWT subject. Anonymous requests never get this far. */
    @Bean
    KeyResolver callerKeyResolver(GatewayEdgeProperties properties) {
        var prefix = properties.rateLimit().keyPrefix() + ":caller:";
        return exchange -> exchange.getPrincipal()
                .map(principal -> prefix + principal.getName());
    }

    @Bean
    TraceBoundary traceBoundary() {
        return new TraceBoundary();
    }

    @Bean
    RequestIdWebFilter requestIdWebFilter() {
        return new RequestIdWebFilter();
    }

    @Bean
    AccessLogWebFilter accessLogWebFilter() {
        return new AccessLogWebFilter();
    }

    @Bean
    GatewayErrorHandler gatewayErrorHandler() {
        return new GatewayErrorHandler();
    }

    @Bean
    CallerHeadersGlobalFilter callerHeadersGlobalFilter() {
        return new CallerHeadersGlobalFilter();
    }
}
