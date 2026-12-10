package io.github.yitingzhiqi.trustscf.knowledge.storage;

import java.util.Optional;

/** Where originals live (S3 API). Every failure to reach the store is a {@link StorageUnavailableException}. */
public interface ObjectStore {

    /** Writes or overwrites {@code key}. Keys are content-addressed, so a repeated put writes the same bytes. */
    void put(String key, byte[] content, String contentType);

    /** The object's bytes, or empty when no object has this key. */
    Optional<byte[]> get(String key);
}
