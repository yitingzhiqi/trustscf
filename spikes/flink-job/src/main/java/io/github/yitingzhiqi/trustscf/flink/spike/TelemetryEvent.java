package io.github.yitingzhiqi.trustscf.flink.spike;

/**
 * One cold-chain sensor reading, as published by iot-ingest to Kafka. Synthetic data only.
 *
 * <p>A Java record: Flink 2.x serializes records as POJOs, so no Kryo fallback is involved.
 *
 * @param eventId unique per reading; the idempotency key all the way into ClickHouse
 * @param eventTime epoch milliseconds when the device took the reading
 */
public record TelemetryEvent(
        String eventId, String deviceId, String batchId, long eventTime, double temperatureC, double humidityPct) {
}
