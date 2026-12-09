package io.github.yitingzhiqi.trustscf.iot.ingest;

import io.github.yitingzhiqi.trustscf.iot.api.TelemetryEvent;

/** Where accepted readings go (Kafka in production). Must throw if the write is not confirmed. */
public interface TelemetryPublisher {

    void publish(TelemetryEvent event);
}
