package io.github.yitingzhiqi.trustscf.llmgateway;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import org.springframework.util.unit.DataSize;

final class MemoryResponseCache implements ResponseCache {

    private final Clock clock;
    private final Map<String, ExpiringEntry> entries = new HashMap<>();

    MemoryResponseCache(Clock clock) {
        this.clock = clock;
    }

    static ResponseCaches disabled() {
        var config = new CacheSettings(false, "test", Duration.ofHours(24), Duration.ofDays(7),
                DataSize.ofMegabytes(1));
        return new ResponseCaches(config, null, Clock.systemUTC());
    }

    @Override
    public Entry lookup(String key) {
        var entry = entries.get(key);
        if (entry == null || !clock.instant().isBefore(entry.expiresAt())) {
            entries.remove(key);
            return null;
        }
        return entry.value();
    }

    @Override
    public void store(String key, Entry entry, Duration ttl) {
        entries.put(key, new ExpiringEntry(entry, clock.instant().plus(ttl)));
    }

    private record ExpiringEntry(Entry value, Instant expiresAt) {
    }
}
