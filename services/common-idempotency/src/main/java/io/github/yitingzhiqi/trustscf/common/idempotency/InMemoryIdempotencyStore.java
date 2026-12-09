package io.github.yitingzhiqi.trustscf.common.idempotency;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Single-JVM {@link IdempotencyStore} with TTLs driven by a {@link Clock}. For unit tests and
 * single-instance tools only: it does not protect a service that runs more than one instance.
 */
public class InMemoryIdempotencyStore implements IdempotencyStore {

    private record Entry(String value, Instant expiresAt) {
    }

    private final ConcurrentMap<String, Entry> entries = new ConcurrentHashMap<>();
    private final Clock clock;

    public InMemoryIdempotencyStore(Clock clock) {
        this.clock = clock;
    }

    @Override
    public boolean putIfAbsent(String key, String value, Duration ttl) {
        var put = new AtomicBoolean();
        entries.compute(key, (k, current) -> {
            if (live(current)) {
                return current;
            }
            put.set(true);
            return new Entry(value, clock.instant().plus(ttl));
        });
        return put.get();
    }

    @Override
    public String get(String key) {
        var entry = entries.get(key);
        return live(entry) ? entry.value() : null;
    }

    @Override
    public boolean replaceIfEquals(String key, String expected, String newValue, Duration ttl) {
        var replaced = new AtomicBoolean();
        entries.computeIfPresent(key, (k, current) -> {
            if (live(current) && current.value().equals(expected)) {
                replaced.set(true);
                return new Entry(newValue, clock.instant().plus(ttl));
            }
            return current;
        });
        return replaced.get();
    }

    @Override
    public boolean deleteIfEquals(String key, String expected) {
        var deleted = new AtomicBoolean();
        entries.computeIfPresent(key, (k, current) -> {
            if (live(current) && current.value().equals(expected)) {
                deleted.set(true);
                return null;
            }
            return current;
        });
        return deleted.get();
    }

    private boolean live(Entry entry) {
        return entry != null && clock.instant().isBefore(entry.expiresAt());
    }
}
