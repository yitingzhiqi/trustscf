package io.github.yitingzhiqi.trustscf.common.idempotency;

import java.time.Duration;

/**
 * The four atomic key-value operations {@link IdempotencyGuard} needs. Production uses
 * {@link RedisIdempotencyStore}; {@link InMemoryIdempotencyStore} lets unit tests run the same
 * guard logic without containers. Every operation must be atomic on its own.
 */
public interface IdempotencyStore {

    /** Sets {@code key} to {@code value} with a TTL only if the key is absent. */
    boolean putIfAbsent(String key, String value, Duration ttl);

    /** Current value, or {@code null} when absent or expired. */
    String get(String key);

    /** Replaces the value (and resets the TTL) only if it still equals {@code expected}. */
    boolean replaceIfEquals(String key, String expected, String newValue, Duration ttl);

    /** Deletes the key only if its value still equals {@code expected}. */
    boolean deleteIfEquals(String key, String expected);
}
