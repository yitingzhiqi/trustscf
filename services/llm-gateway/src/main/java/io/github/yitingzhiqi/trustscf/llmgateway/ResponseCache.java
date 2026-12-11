package io.github.yitingzhiqi.trustscf.llmgateway;

import java.time.Duration;
import java.time.Instant;

interface ResponseCache {

    Entry lookup(String key);

    void store(String key, Entry entry, Duration ttl);

    record Entry(int status, String contentType, String servedModel, byte[] body, Instant createdAt) {
    }
}
