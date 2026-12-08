package io.github.yitingzhiqi.trustscf.spike.libs.idempotency;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

/**
 * Redis primitives used by consumers and entry points: an idempotency key
 * (first caller wins until the TTL expires), a two-phase idempotency record for
 * consumers (PROCESSING, then DONE only after the work succeeded) and a simple
 * owner-checked lock.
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

    /** Mark DONE only if the key is still ours (PROCESSING with our token). */
    private static final RedisScript<Long> COMPLETE_IF_OWNER = RedisScript.of("""
            if redis.call('get', KEYS[1]) == ARGV[1] then
              redis.call('set', KEYS[1], ARGV[2], 'PX', ARGV[3])
              return 1
            end
            return 0
            """, Long.class);

    static final String DONE = "DONE";
    private static final String PROCESSING_PREFIX = "PROCESSING:";

    /** Outcome of {@link #begin}: whether the caller may process the message now. */
    public enum Claim {
        /** Caller owns the key and must call {@link #complete} or {@link #abort}. */
        ACQUIRED,
        /** Another attempt is processing it right now; retry later. */
        IN_PROGRESS,
        /** Already processed successfully; skip. */
        DONE
    }

    /** Result of {@link #begin}: the claim, plus the owner token when acquired. */
    public record Attempt(Claim claim, String token) {
    }

    private final StringRedisTemplate redis;

    public IdempotencyGuard(StringRedisTemplate redis) {
        this.redis = redis;
    }

    /** Returns true only for the first caller with this key within the TTL. */
    public boolean firstTime(String key, Duration ttl) {
        return Boolean.TRUE.equals(redis.opsForValue().setIfAbsent("idem:" + key, "1", ttl));
    }

    /**
     * Starts processing {@code key}. The key holds PROCESSING for at most
     * {@code processingTtl}: if the process dies before {@link #complete}, the key
     * expires and a redelivery is processed again (at-least-once, never lost).
     */
    public Attempt begin(String key, Duration processingTtl) {
        var token = PROCESSING_PREFIX + UUID.randomUUID();
        if (Boolean.TRUE.equals(redis.opsForValue().setIfAbsent("idem:" + key, token, processingTtl))) {
            return new Attempt(Claim.ACQUIRED, token);
        }
        var current = redis.opsForValue().get("idem:" + key);
        if (DONE.equals(current)) {
            return new Attempt(Claim.DONE, null);
        }
        // current == null means the PROCESSING key just expired: treat as busy, the retry will acquire it.
        return new Attempt(Claim.IN_PROGRESS, null);
    }

    /** Records success; later deliveries of {@code key} are skipped for {@code doneTtl}. */
    public boolean complete(String key, String token, Duration doneTtl) {
        Long ok = redis.execute(COMPLETE_IF_OWNER, List.of("idem:" + key), token, DONE,
                String.valueOf(doneTtl.toMillis()));
        return ok != null && ok == 1L;
    }

    /** Gives the key up after a failure so the redelivered message is processed again. */
    public boolean abort(String key, String token) {
        Long deleted = redis.execute(RELEASE_IF_OWNER, List.of("idem:" + key), token);
        return deleted != null && deleted == 1L;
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
