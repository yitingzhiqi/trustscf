package io.github.yitingzhiqi.trustscf.iot.api;

import java.time.Instant;

/**
 * One reading published by a cold-chain device, as the JSON body of an MQTT message on
 * {@link IotTopics#telemetry(String, String)}. All data in this project is synthetic.
 *
 * <p>The device signs the exact payload bytes it publishes ({@link DeviceSignatures}); the
 * signature travels in the MQTT 5 user property {@link #SIGNATURE_PROPERTY}, so the JSON body
 * never needs canonicalisation.
 *
 * @param deviceId    stable device id, for example {@code DEV-000001}
 * @param batchId     shipment batch the device travels with, for example {@code BATCH-00001}
 * @param seq         per-device sequence number, starting at 1 and increasing by one per reading;
 *                    {@code deviceId + seq} is the idempotency key
 * @param ts          device clock at measurement time
 * @param temperature degrees Celsius
 * @param humidity    relative humidity in percent
 * @param latitude    WGS-84 latitude
 * @param longitude   WGS-84 longitude
 * @param battery     battery level in percent
 * @param transportEnd optional marker for the last reading in this transport
 */
public record TelemetryReading(
        String deviceId,
        String batchId,
        long seq,
        Instant ts,
        double temperature,
        double humidity,
        double latitude,
        double longitude,
        double battery,
        Boolean transportEnd) {

    public TelemetryReading(String deviceId, String batchId, long seq, Instant ts, double temperature,
            double humidity, double latitude, double longitude, double battery) {
        this(deviceId, batchId, seq, ts, temperature, humidity, latitude, longitude, battery, null);
    }

    /** MQTT 5 user property holding the Base64 Ed25519 signature over the payload bytes. */
    public static final String SIGNATURE_PROPERTY = "sig";

    /** Idempotency key and Kafka event id: {@code <deviceId>:<seq>}. */
    public String eventId() {
        return deviceId + ":" + seq;
    }
}
