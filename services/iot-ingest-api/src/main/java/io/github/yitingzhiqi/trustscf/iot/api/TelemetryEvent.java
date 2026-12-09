package io.github.yitingzhiqi.trustscf.iot.api;

import java.time.Instant;

/**
 * Message iot-ingest writes to Kafka topic {@link IotTopics#telemetryKafka(String)} for every
 * accepted reading, keyed by {@code deviceId} (per-device ordering within a partition).
 *
 * <p>{@code rawPayload} and {@code signature} are kept so anyone downstream (Flink batching,
 * an auditor) can re-verify that the device really sent these bytes, with only the device's
 * public key. See docs/iot/telemetry-messages.md.
 *
 * @param schemaVersion format version of this record, currently {@value #SCHEMA_VERSION}
 * @param eventId       {@code <deviceId>:<seq>}; consumers dedupe on it
 * @param receivedAt    iot-ingest clock when the reading was accepted
 * @param reading       the decoded reading
 * @param rawPayload    Base64 of the exact MQTT payload bytes the device signed
 * @param signature     Base64 Ed25519 signature over those bytes
 */
public record TelemetryEvent(
        int schemaVersion,
        String eventId,
        Instant receivedAt,
        TelemetryReading reading,
        String rawPayload,
        String signature) {

    public static final int SCHEMA_VERSION = 1;
}
