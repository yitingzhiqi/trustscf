package io.github.yitingzhiqi.trustscf.iot.ingest.verify;

import io.github.yitingzhiqi.trustscf.iot.api.IotTopics;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Reads a batch window's original file and recomputes its Merkle root exactly as flink-jobs does
 * ({@code BatchFileCodec}, {@code TelemetryRecords}, {@code BatchAssembler}; format in docs/iot/merkle-batches.md):
 * <ul>
 *   <li>file: UTF-8 NDJSON, each line {@code {"eventId","rawPayload":<Base64>,"signature":<Base64>}};</li>
 *   <li>reading: every field is read from the signed payload bytes, never from a decoded copy;</li>
 *   <li>leaf data: {@code uint32_be(len(payload)) || payload || signature};</li>
 *   <li>leaf order: dedupe on event id keeping the smaller leaf hash (unsigned bytes), then sort by device id,
 *       then by {@code seq} as a number.</li>
 * </ul>
 * Changing any of this makes every root already on chain unverifiable, so the rules are pinned by a test vector
 * shared with flink-jobs ({@code BatchFileTest}).
 */
final class BatchFile {

    /** iot-ingest caps payloads at 4 KiB by default; a larger value here only guards memory. */
    static final int MAX_PAYLOAD_BYTES = 64 * 1024;
    /** Last instant ClickHouse {@code DateTime64(3, 'UTC')} can hold, the same bound as the job applies. */
    static final long MAX_EVENT_TIME_MS = Instant.parse("2299-12-31T23:59:59.999Z").toEpochMilli();

    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final Comparator<Reading> LEAF_ORDER =
            Comparator.comparing(Reading::deviceId).thenComparingLong(Reading::seq);

    /** One valid line: the reading's identity and its leaf hash. */
    record Reading(String eventId, String deviceId, String batchId, long seq, long eventTime, byte[] leaf) {
    }

    /**
     * @param recomputedRoot hex root over the valid readings; null when there are none
     * @param readings       valid lines, duplicates included (the job writes each reading once)
     * @param problems       one human-readable reason per line or rule the job would never produce
     */
    record Result(String recomputedRoot, int readings, List<String> problems) {
    }

    private BatchFile() {
    }

    /** Checks every line against the window and recomputes the root; any problem means the file was altered. */
    static Result verify(byte[] file, String batchId, long windowStart, long windowEnd) {
        List<String> problems = new ArrayList<>();
        List<Reading> readings = new ArrayList<>();
        String[] lines = new String(file, StandardCharsets.UTF_8).split("\n", -1);
        for (int i = 0; i < lines.length; i++) {
            if (lines[i].isEmpty()) {
                continue;
            }
            Optional<Reading> parsed = parseLine(lines[i]);
            if (parsed.isEmpty()) {
                problems.add("line " + (i + 1) + ": not a valid signed reading");
                continue;
            }
            Reading r = parsed.get();
            if (!r.batchId().equals(batchId)) {
                problems.add("line " + (i + 1) + ": " + r.eventId() + " belongs to batch " + r.batchId());
            } else if (r.eventTime() < windowStart || r.eventTime() >= windowEnd) {
                problems.add("line " + (i + 1) + ": " + r.eventId() + " is outside the window");
            }
            readings.add(r);
        }
        if (readings.size() != readings.stream().map(Reading::eventId).distinct().count()) {
            problems.add("duplicate event ids: the job writes each reading once");
        }
        return new Result(readings.isEmpty() ? null : root(readings), readings.size(), List.copyOf(problems));
    }

    /** Root over the readings in leaf order, after the job's dedupe rule. */
    static String root(List<Reading> readings) {
        Map<String, Reading> byEventId = new HashMap<>();
        for (Reading r : readings) {
            byEventId.merge(r.eventId(), r, (a, b) -> Arrays.compareUnsigned(a.leaf(), b.leaf()) <= 0 ? a : b);
        }
        List<Reading> leaves = new ArrayList<>(byEventId.values());
        leaves.sort(LEAF_ORDER);
        return HexFormat.of().formatHex(MerkleTree.root(leaves.stream().map(Reading::leaf).toList()));
    }

    static Optional<Reading> parseLine(String line) {
        try {
            JsonNode n = MAPPER.readTree(line);
            if (n == null || !n.isObject() || !n.path("eventId").isString() || !n.path("rawPayload").isString()
                    || !n.path("signature").isString()) {
                return Optional.empty();
            }
            String eventId = n.get("eventId").asString();
            return fromPayload(Base64.getDecoder().decode(n.get("rawPayload").asString()),
                    n.get("signature").asString()).filter(r -> r.eventId().equals(eventId));
        } catch (JacksonException | IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    /** The job's TelemetryRecords.fromPayload: empty when the payload is not a well-formed reading. */
    static Optional<Reading> fromPayload(byte[] payload, String signatureBase64) {
        if (payload.length == 0 || payload.length > MAX_PAYLOAD_BYTES || signatureBase64.isEmpty()) {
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
            if (!IotTopics.isValidId(deviceId) || !IotTopics.isValidId(batchId) || seq == null
                    || !seq.isIntegralNumber() || !seq.canConvertToLong() || seq.asLong() < 1 || ts == null
                    || temperature == null || !temperature.isNumber() || humidity == null || !humidity.isNumber()
                    || (!transportEnd.isMissingNode() && !transportEnd.isBoolean())) {
                return Optional.empty();
            }
            long eventTime = Instant.parse(ts).toEpochMilli();
            if (eventTime <= 0 || eventTime > MAX_EVENT_TIME_MS) {
                return Optional.empty();
            }
            long sequence = seq.asLong();
            byte[] leafData = ByteBuffer.allocate(4 + payload.length + signature.length)
                    .putInt(payload.length).put(payload).put(signature).array();
            return Optional.of(new Reading(deviceId + ":" + sequence, deviceId, batchId, sequence, eventTime,
                    MerkleTree.leafHash(leafData)));
        } catch (JacksonException | IllegalArgumentException | DateTimeException | ArithmeticException e) {
            return Optional.empty();
        }
    }

    private static String text(JsonNode n, String field) {
        JsonNode v = n.get(field);
        return v != null && v.isString() ? v.asString() : null;
    }
}
