package io.github.yitingzhiqi.trustscf.llmgateway;

import java.time.Clock;
import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.dao.DataAccessException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.node.ObjectNode;

final class ResponseCaches {

    private static final Logger log = LoggerFactory.getLogger(ResponseCaches.class);

    private final CacheSettings settings;
    private final ResponseCache cache;
    private final Clock clock;

    ResponseCaches(CacheSettings settings, ResponseCache cache, Clock clock) {
        this.settings = settings;
        this.cache = cache;
        this.clock = clock;
    }

    String initialStatus() {
        return settings.enabled() ? "skip" : "disabled";
    }

    Lookup lookup(String endpoint, String caller, ObjectNode body, String cacheSegment,
            Iterable<String> cacheControl) {
        if (!settings.enabled()) {
            return new Lookup("disabled", null, null);
        }
        if (bypass(cacheControl)) {
            return new Lookup("bypass", null, null);
        }
        if (!CacheKeys.eligible(endpoint, body)) {
            return new Lookup("skip", null, null);
        }
        String key;
        try {
            key = CacheKeys.key(settings.keyPrefix(), endpoint, caller, body, cacheSegment);
        } catch (JacksonException | ArithmeticException error) {
            // Jackson bounds plain-decimal expansion. Forward requests that cannot be normalized.
            return new Lookup("skip", null, null);
        }
        try {
            var entry = cache.lookup(key);
            return new Lookup(entry == null ? "miss" : "hit", key, entry);
        } catch (DataAccessException error) {
            unavailable("lookup", error);
            return new Lookup("unavailable", key, null);
        }
    }

    /** The entry of a key found by other means; Redis failures are the caller's to handle. */
    ResponseCache.Entry load(String key) {
        return cache.lookup(key);
    }

    /** Answers of a stand-in are not kept, or they would outlast the outage. */
    static boolean cacheable(Lookup lookup, ProxyService.Result result) {
        return lookup.key() != null && result.outcome().reply().status() / 100 == 2 && result.attempts() == 1
                && result.fallbackReasons().isEmpty();
    }

    String store(String endpoint, Lookup lookup, ProxyService.Result result) {
        var reply = result.outcome().reply();
        if (!cacheable(lookup, result)) {
            return lookup.status();
        }
        if (reply.body().length > settings.maxEntrySize().toBytes()) {
            return lookup.status().equals("unavailable") ? "unavailable" : "too_large";
        }
        Duration ttl = ChatRoutes.CHAT.equals(endpoint) ? settings.chatTtl() : settings.embeddingTtl();
        try {
            cache.store(lookup.key(), new ResponseCache.Entry(reply.status(), reply.contentType(),
                    result.outcome().target().qualifiedName(), reply.body(), clock.instant()), ttl);
            return lookup.status();
        } catch (DataAccessException | JacksonException error) {
            unavailable("store", error);
            return "unavailable";
        }
    }

    private static boolean bypass(Iterable<String> headers) {
        for (String value : headers) {
            for (String directive : value.split(",")) {
                String name = directive.strip();
                if (name.equalsIgnoreCase("no-cache") || name.equalsIgnoreCase("no-store")) {
                    return true;
                }
            }
        }
        return false;
    }

    private static void unavailable(String phase, RuntimeException error) {
        Throwable cause = error.getCause() == null ? error : error.getCause();
        log.atWarn().addKeyValue("event", "cache_unavailable").addKeyValue("phase", phase)
                .addKeyValue("exception", cause.getClass().getSimpleName()).log("LLM gateway cache unavailable");
    }

    record Lookup(String status, String key, ResponseCache.Entry entry) {
    }

    @Configuration(proxyBeanMethods = false)
    static class Wiring {

        @Bean
        ResponseCaches responseCaches(CacheSettings settings, ObjectProvider<ResponseCache> cache, Clock clock,
                GatewayProperties gateway) {
            settings.validateResponseLimit(gateway.maxResponseBody());
            return new ResponseCaches(settings, cache.getIfAvailable(), clock);
        }
    }
}
