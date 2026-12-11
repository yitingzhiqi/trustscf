package io.github.yitingzhiqi.trustscf.flink.iot;

/**
 * One device reading as signed by the device. Every field except {@code signature} is read from the
 * signed payload bytes themselves, never from the decoded copy iot-ingest puts next to them, so what is
 * hashed and what is aggregated cannot drift apart. Synthetic data only.
 *
 * <p>A Java record: Flink 2.x serializes records as POJOs, without the Kryo fallback.
 *
 * @param eventId     {@code <deviceId>:<seq>}, the idempotency key (docs/iot/telemetry-messages.md)
 * @param eventTime   device measurement time, epoch milliseconds (the event time of the windows)
 * @param rawPayload  Base64 (standard alphabet, padded) of the exact payload bytes the device signed
 * @param signature   Base64 Ed25519 signature over those bytes, kept for auditors
 * @param transportEnd whether this is the device's last reading for the transport
 */
public record TelemetryRecord(
        String eventId,
        String deviceId,
        String batchId,
        long seq,
        long eventTime,
        double temperatureC,
        double humidityPct,
        String rawPayload,
        String signature,
        boolean transportEnd) {

    boolean belongsTo(long windowStart, long windowEnd) {
        return eventTime >= windowStart && eventTime < windowEnd;
    }

    /** The exact payload bytes the device signed. */
    public byte[] payloadBytes() {
        return java.util.Base64.getDecoder().decode(rawPayload);
    }

    /**
     * Input of the Merkle leaf hash: {@code uint32_be(len(payload)) || payload || signature}. The signature is
     * covered too, so the anchored root also pins the proof of origin; the length prefix keeps the split
     * between payload and signature unambiguous.
     */
    public byte[] leafData() {
        byte[] payload = payloadBytes();
        byte[] sig = java.util.Base64.getDecoder().decode(signature);
        return java.nio.ByteBuffer.allocate(4 + payload.length + sig.length)
                .putInt(payload.length).put(payload).put(sig).array();
    }
}
