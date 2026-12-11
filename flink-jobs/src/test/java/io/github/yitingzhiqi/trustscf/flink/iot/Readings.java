package io.github.yitingzhiqi.trustscf.flink.iot;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.time.Instant;
import java.util.Base64;
import java.util.Locale;

/** Synthetic signed readings and iot-ingest envelopes, shaped like device-sim and iot-ingest produce them. */
final class Readings {

    static final ObjectMapper MAPPER = new ObjectMapper();
    private static final KeyPair KEYS = keys();

    private Readings() {
    }

    static String payload(String deviceId, String batchId, long seq, Instant ts, double temperature) {
        return String.format(Locale.ROOT,
                "{\"deviceId\":\"%s\",\"batchId\":\"%s\",\"seq\":%d,\"ts\":\"%s\",\"temperature\":%.2f,"
                        + "\"humidity\":88.1,\"latitude\":23.112345,\"longitude\":113.334567,\"battery\":96.52}",
                deviceId, batchId, seq, ts, temperature);
    }

    static String endPayload(String deviceId, String batchId, long seq, Instant ts, double temperature) {
        String reading = payload(deviceId, batchId, seq, ts, temperature);
        return reading.substring(0, reading.length() - 1) + ",\"transportEnd\":true}";
    }

    static String sign(String payload) {
        try {
            Signature s = Signature.getInstance("Ed25519");
            s.initSign(KEYS.getPrivate());
            s.update(payload.getBytes(StandardCharsets.UTF_8));
            return Base64.getEncoder().encodeToString(s.sign());
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    static TelemetryRecord record(String deviceId, String batchId, long seq, Instant ts, double temperature) {
        String payload = payload(deviceId, batchId, seq, ts, temperature);
        return TelemetryRecords.fromPayload(payload.getBytes(StandardCharsets.UTF_8), sign(payload)).orElseThrow();
    }

    /** The Kafka value iot-ingest writes for this payload (docs/iot/telemetry-messages.md section 3). */
    static String envelope(String payload) {
        return envelope(payload, null);
    }

    static String envelope(String payload, String eventIdOverride) {
        try {
            var reading = MAPPER.readTree(payload);
            String eventId = eventIdOverride != null ? eventIdOverride
                    : reading.get("deviceId").asText() + ":" + reading.get("seq").asLong();
            var n = MAPPER.createObjectNode()
                    .put("schemaVersion", 1)
                    .put("eventId", eventId)
                    .put("receivedAt", Instant.now().toString());
            n.set("reading", reading);
            n.put("rawPayload", Base64.getEncoder().encodeToString(payload.getBytes(StandardCharsets.UTF_8)));
            n.put("signature", sign(payload));
            return n.toString();
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static KeyPair keys() {
        try {
            return KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
