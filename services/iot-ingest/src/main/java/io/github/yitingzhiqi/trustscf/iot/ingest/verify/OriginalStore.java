package io.github.yitingzhiqi.trustscf.iot.ingest.verify;

import java.util.Optional;

/** Read-only access to the batch files flink-jobs wrote to object storage (SeaweedFS, plain S3 API). */
interface OriginalStore {

    /** @return the object's bytes, or empty when there is no such object */
    Optional<byte[]> get(String key);
}
