package io.github.yitingzhiqi.trustscf.llmgateway;

import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataRetrievalFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

@Component
@ConditionalOnProperty(prefix = "trustscf.llm-gateway.cache", name = "enabled", matchIfMissing = true)
final class RedisResponseCache implements ResponseCache {

    private static final RedisScript<Long> DELETE_INVALID = RedisScript.of("""
            if redis.call('GET', KEYS[1]) == ARGV[1] then
                return redis.call('DEL', KEYS[1])
            end
            return 0
            """, Long.class);

    private final StringRedisTemplate redis;
    private final JsonMapper json;

    RedisResponseCache(StringRedisTemplate redis, JsonMapper json) {
        this.redis = redis;
        this.json = json;
    }

    @Override
    public Entry lookup(String key) {
        String value = redis.opsForValue().get(key);
        if (value == null) {
            return null;
        }
        try {
            return decode(value);
        } catch (JacksonException | IllegalArgumentException | DateTimeParseException error) {
            try {
                // A concurrent request might already have replaced the invalid value.
                redis.execute(DELETE_INVALID, List.of(key), value);
            } catch (DataAccessException deletionError) {
                error.addSuppressed(deletionError);
            }
            throw new DataRetrievalFailureException("Invalid cached response", error);
        }
    }

    @Override
    public void store(String key, Entry entry, Duration ttl) {
        var value = json.createObjectNode()
                .put("status", entry.status())
                .put("contentType", entry.contentType())
                .put("servedModel", entry.servedModel())
                .put("body", Base64.getEncoder().encodeToString(entry.body()))
                .put("createdAt", entry.createdAt().toString());
        // Use milliseconds so both whole-second and fractional TTLs are sent as SET with PX.
        redis.opsForValue().set(key, json.writeValueAsString(value), Math.max(1L, TimeUnit.MILLISECONDS.convert(ttl)),
                TimeUnit.MILLISECONDS);
    }

    private Entry decode(String value) {
        var node = json.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(value);
        var status = node.path("status");
        var contentType = node.path("contentType");
        var servedModel = node.path("servedModel");
        var body = node.path("body");
        var createdAt = node.path("createdAt");
        var target = ModelTarget.parse(servedModel.stringValue());
        if (!status.isIntegralNumber() || !status.canConvertToInt() || status.intValue() / 100 != 2
                || !(contentType.isString() || contentType.isNull())
                || target == null || !target.supported() || !body.isString() || !createdAt.isString()) {
            throw new IllegalArgumentException("Invalid cached response fields");
        }
        return new Entry(status.intValue(), contentType.stringValue(), target.qualifiedName(),
                Base64.getDecoder().decode(body.stringValue()), Instant.parse(createdAt.stringValue()));
    }
}
