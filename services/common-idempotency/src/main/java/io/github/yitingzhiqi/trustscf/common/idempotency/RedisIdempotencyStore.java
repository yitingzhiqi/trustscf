package io.github.yitingzhiqi.trustscf.common.idempotency;

import java.time.Duration;
import java.util.List;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

/** {@link IdempotencyStore} on Redis: SET NX PX, plus Lua scripts for the compare-and-* steps. */
public class RedisIdempotencyStore implements IdempotencyStore {

    private static final RedisScript<Long> REPLACE_IF_EQUALS = RedisScript.of("""
            if redis.call('get', KEYS[1]) == ARGV[1] then
              redis.call('set', KEYS[1], ARGV[2], 'PX', ARGV[3])
              return 1
            end
            return 0
            """, Long.class);

    private static final RedisScript<Long> DELETE_IF_EQUALS = RedisScript.of("""
            if redis.call('get', KEYS[1]) == ARGV[1] then
              return redis.call('del', KEYS[1])
            end
            return 0
            """, Long.class);

    private final StringRedisTemplate redis;

    public RedisIdempotencyStore(StringRedisTemplate redis) {
        this.redis = redis;
    }

    @Override
    public boolean putIfAbsent(String key, String value, Duration ttl) {
        return Boolean.TRUE.equals(redis.opsForValue().setIfAbsent(key, value, ttl));
    }

    @Override
    public String get(String key) {
        return redis.opsForValue().get(key);
    }

    @Override
    public boolean replaceIfEquals(String key, String expected, String newValue, Duration ttl) {
        Long ok = redis.execute(REPLACE_IF_EQUALS, List.of(key), expected, newValue, String.valueOf(ttl.toMillis()));
        return ok != null && ok == 1L;
    }

    @Override
    public boolean deleteIfEquals(String key, String expected) {
        Long deleted = redis.execute(DELETE_IF_EQUALS, List.of(key), expected);
        return deleted != null && deleted == 1L;
    }
}
