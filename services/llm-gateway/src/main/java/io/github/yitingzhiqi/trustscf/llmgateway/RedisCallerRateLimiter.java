package io.github.yitingzhiqi.trustscf.llmgateway;

import java.util.List;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataRetrievalFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(prefix = "trustscf.llm-gateway.rate-limit", name = "enabled", matchIfMissing = true)
final class RedisCallerRateLimiter implements CallerRateLimiter {

    // Return counts capped at the thresholds needed by the caller. Lua numbers need not represent
    // a large Redis token counter exactly once it is above the configured integer quota.
    private static final RedisScript<?> CHECK = RedisScript.of("""
            local tokens = tonumber(redis.call('GET', KEYS[2]) or '0')
            local limit = tonumber(ARGV[1])
            if tokens >= limit then
                local requests = tonumber(redis.call('GET', KEYS[1]) or '0')
                return {requests, limit}
            end
            local requests = redis.call('INCR', KEYS[1])
            if requests == 1 then
                redis.call('EXPIRE', KEYS[1], 120)
            end
            return {requests, tokens}
            """, List.class);

    private static final RedisScript<Long> CHARGE = RedisScript.of("""
            local new_key = redis.call('EXISTS', KEYS[1]) == 0
            redis.call('INCRBY', KEYS[1], ARGV[1])
            if new_key then
                redis.call('EXPIRE', KEYS[1], 172800)
            end
            return 1
            """, Long.class);

    private final StringRedisTemplate redis;

    RedisCallerRateLimiter(StringRedisTemplate redis) {
        this.redis = redis;
    }

    @Override
    public Counters check(String requestKey, String tokenKey, int tokenLimit) {
        Object result = redis.execute(CHECK, List.of(requestKey, tokenKey), Integer.toString(tokenLimit));
        if (!(result instanceof List<?> values) || values.size() != 2
                || !(values.get(0) instanceof Long requests) || !(values.get(1) instanceof Long tokens)) {
            throw new DataRetrievalFailureException("Unexpected Redis rate limit check result");
        }
        return new Counters(requests, tokens);
    }

    @Override
    public void charge(String tokenKey, long tokens) {
        Long result = redis.execute(CHARGE, List.of(tokenKey), Long.toString(tokens));
        if (!Long.valueOf(1).equals(result)) {
            throw new DataRetrievalFailureException("Unexpected Redis rate limit charge result");
        }
    }

}
