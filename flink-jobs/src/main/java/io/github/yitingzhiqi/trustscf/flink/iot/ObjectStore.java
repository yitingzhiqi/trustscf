package io.github.yitingzhiqi.trustscf.flink.iot;

import java.util.Optional;

/** The little of S3 this job needs. Implementations must be safe to call again after a failure. */
public interface ObjectStore extends AutoCloseable {

    Optional<byte[]> get(String key);

    void put(String key, byte[] content);

    @Override
    void close();
}
