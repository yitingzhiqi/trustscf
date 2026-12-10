package io.github.yitingzhiqi.trustscf.knowledge.document;

import io.github.yitingzhiqi.trustscf.knowledge.storage.ObjectStore;
import io.github.yitingzhiqi.trustscf.knowledge.storage.StorageUnavailableException;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/** Test double of the S3 store; can be switched off to simulate an outage. */
public final class InMemoryObjectStore implements ObjectStore {

    private final Map<String, byte[]> objects = new ConcurrentHashMap<>();
    private final AtomicInteger puts = new AtomicInteger();
    private volatile boolean down;

    public void setDown(boolean down) {
        this.down = down;
    }

    public int puts() {
        return puts.get();
    }

    public void replace(String key, byte[] content) {
        objects.put(key, content.clone());
    }

    public void delete(String key) {
        objects.remove(key);
    }

    @Override
    public void put(String key, byte[] content, String contentType) {
        if (down) {
            throw new StorageUnavailableException("store down", null);
        }
        puts.incrementAndGet();
        objects.put(key, content.clone());
    }

    @Override
    public Optional<byte[]> get(String key) {
        if (down) {
            throw new StorageUnavailableException("store down", null);
        }
        return Optional.ofNullable(objects.get(key)).map(byte[]::clone);
    }
}
