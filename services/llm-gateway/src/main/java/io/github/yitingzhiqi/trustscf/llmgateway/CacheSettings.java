package io.github.yitingzhiqi.trustscf.llmgateway;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.util.unit.DataSize;

@ConfigurationProperties("trustscf.llm-gateway.cache")
record CacheSettings(@DefaultValue("true") boolean enabled,
        @DefaultValue("trustscf:llm-gateway") String keyPrefix,
        @DefaultValue("24h") Duration chatTtl,
        @DefaultValue("7d") Duration embeddingTtl,
        @DefaultValue("1MB") DataSize maxEntrySize) {

    private static final String PREFIX = "trustscf.llm-gateway.cache.";

    CacheSettings {
        validateTtl("chat-ttl", chatTtl);
        validateTtl("embedding-ttl", embeddingTtl);
        if (maxEntrySize.toBytes() <= 0) {
            throw new IllegalArgumentException(PREFIX + "max-entry-size must be positive");
        }
    }

    void validateResponseLimit(DataSize maxResponseBody) {
        if (maxEntrySize.compareTo(maxResponseBody) > 0) {
            throw new IllegalArgumentException(PREFIX + "max-entry-size must not exceed max-response-body");
        }
    }

    private static void validateTtl(String property, Duration ttl) {
        if (ttl.isZero() || ttl.isNegative()) {
            throw new IllegalArgumentException(PREFIX + property + " must be positive");
        }
    }
}
