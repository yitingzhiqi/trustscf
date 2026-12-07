package io.github.yitingzhiqi.trustscf.spike.libs.idempotency;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

/**
 * Redis primitives used by consumers and entry points: an idempotency key
 * (first caller wins until the TTL expires) and a simple owner-checked lock.
 */
@Component
public class IdempotencyGuard {

    /** Delete the key only if it still holds our token, atomically. */
    private static final RedisScript<Long> RELEASE_IF_OWNER = RedisScript.of("""
            if redis.call('get', KEYS[1]) == ARGV[1] then
              return redis.call('del', KEYS[1])
            end
            return 0
            """, Long.class);

    private final StringRedisTemplate redis;

    public IdempotencyGuard(StringRedisTemplate redis) {
        this.redis = redis;
    }

    /** Returns true only for the first caller with this key within the TTL. */
    public boolean firstTime(String key, Duration ttl) {
        return Boolean.TRUE.equals(redis.opsForValue().setIfAbsent("idem:" + key, "1", ttl));
    }

    /** Returns the owner token when the lock was acquired, or null when someone else holds it. */
    public String tryLock(String name, Duration leaseTime) {
        var token = UUID.randomUUID().toString();
        return Boolean.TRUE.equals(redis.opsForValue().setIfAbsent("lock:" + name, token, leaseTime)) ? token : null;
    }

    /** Releases the lock if, and only if, the caller still owns it. */
    public boolean unlock(String name, String token) {
        Long deleted = redis.execute(RELEASE_IF_OWNER, List.of("lock:" + name), token);
        return deleted != null && deleted == 1L;
    }
}
