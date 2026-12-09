package io.github.yitingzhiqi.trustscf.gateway;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.cloud.gateway.filter.ratelimit.RateLimiter;
import reactor.core.publisher.Mono;

/**
 * Fixed allowance per key, no refill: stands in for Redis in unit tests that check the wiring
 * (which key is used, that a denial becomes 429). The Redis limiter itself is covered by
 * {@code GatewayEdgeRedisIT}.
 */
class InMemoryRateLimiter implements RateLimiter<Object> {

    private final int allowance;
    final Map<String, AtomicInteger> used = new ConcurrentHashMap<>();

    InMemoryRateLimiter(int allowance) {
        this.allowance = allowance;
    }

    @Override
    public Mono<Response> isAllowed(String routeId, String id) {
        var count = used.computeIfAbsent(id, k -> new AtomicInteger()).incrementAndGet();
        return Mono.just(new Response(count <= allowance, Map.of()));
    }

    @Override
    public Map<String, Object> getConfig() {
        return Map.of();
    }

    @Override
    public Class<Object> getConfigClass() {
        return Object.class;
    }

    @Override
    public Object newConfig() {
        return new Object();
    }
}
