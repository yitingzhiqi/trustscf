package io.github.yitingzhiqi.trustscf.flink.iot;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/** Test double for the object store; {@link #shared(String)} survives Flink's serialization of factories. */
final class InMemoryObjectStore implements ObjectStore {

    private static final Map<String, InMemoryObjectStore> SHARED = new ConcurrentHashMap<>();

    final Map<String, byte[]> objects = new ConcurrentHashMap<>();
    final AtomicInteger puts = new AtomicInteger();

    static InMemoryObjectStore shared(String name) {
        return SHARED.computeIfAbsent(name, n -> new InMemoryObjectStore());
    }

    static ClientFactory<ObjectStore> sharedFactory(String name) {
        return () -> shared(name);
    }

    @Override
    public Optional<byte[]> get(String key) {
        return Optional.ofNullable(objects.get(key)).map(byte[]::clone);
    }

    @Override
    public void put(String key, byte[] content) {
        puts.incrementAndGet();
        objects.put(key, content.clone());
    }

    @Override
    public void close() {
    }
}
