package io.github.yitingzhiqi.trustscf.flink.iot;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.time.DateTimeException;
import java.time.Instant;
import java.util.Base64;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Builds a {@link TelemetryRecord} from signed payload bytes. Shared by the job (parsing Kafka) and the
 * verifier (parsing batch files), so both read a payload in exactly the same way.
 */
public final class TelemetryRecords {

    /** Same alphabet as iot-ingest's device ids; batch ids follow it so keys stay within the ledger's alphabet. */
    static final Pattern ID = Pattern.compile("[A-Za-z0-9_-]{1,64}");
    /** iot-ingest caps payloads at 4 KiB by default; a larger value here only guards memory. */
    static final int MAX_PAYLOAD_BYTES = 64 * 1024;
    /** Last instant ClickHouse {@code DateTime64(3, 'UTC')} can hold; later values would poison an insert batch. */
    static final long MAX_EVENT_TIME_MS = Instant.parse("2299-12-31T23:59:59.999Z").toEpochMilli();

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private TelemetryRecords() {
    }

    /**
     * @return empty when the payload is not a well-formed reading (missing or mistyped field, bad id,
     *     timestamp out of range) or the signature is not Base64
     */
    public static Optional<TelemetryRecord> fromPayload(byte[] payload, String signatureBase64) {
        if (payload == null || payload.length == 0 || payload.length > MAX_PAYLOAD_BYTES
                || signatureBase64 == null || signatureBase64.isEmpty()) {
            return Optional.empty();
        }
        try {
            byte[] signature = Base64.getDecoder().decode(signatureBase64);
            if (signature.length == 0) {
                return Optional.empty();
            }
            JsonNode n = MAPPER.readTree(payload);
            if (n == null || !n.isObject()) {
                return Optional.empty();
            }
            String deviceId = text(n, "deviceId");
            String batchId = text(n, "batchId");
            JsonNode seq = n.get("seq");
            String ts = text(n, "ts");
            JsonNode temperature = n.get("temperature");
            JsonNode humidity = n.get("humidity");
            JsonNode transportEnd = n.path("transportEnd");
            if (!isId(deviceId) || !isId(batchId) || seq == null || !seq.isIntegralNumber() || !seq.canConvertToLong()
                    || seq.asLong() < 1 || ts == null || temperature == null || !temperature.isNumber()
                    || humidity == null || !humidity.isNumber()
                    || (!transportEnd.isMissingNode() && !transportEnd.isBoolean())) {
                return Optional.empty();
            }
            long eventTime = Instant.parse(ts).toEpochMilli();
            if (eventTime <= 0 || eventTime > MAX_EVENT_TIME_MS) {
                return Optional.empty();
            }
            long sequence = seq.asLong();
            return Optional.of(new TelemetryRecord(deviceId + ":" + sequence, deviceId, batchId, sequence, eventTime,
                    temperature.asDouble(), humidity.asDouble(), Base64.getEncoder().encodeToString(payload),
                    Base64.getEncoder().encodeToString(signature), transportEnd.booleanValue()));
        } catch (IOException | IllegalArgumentException | DateTimeException | ArithmeticException e) {
            return Optional.empty();
        }
    }

    static boolean isId(String value) {
        return value != null && ID.matcher(value).matches();
    }

    private static String text(JsonNode n, String field) {
        JsonNode v = n.get(field);
        return v != null && v.isTextual() ? v.asText() : null;
    }
}
