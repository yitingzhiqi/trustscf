package io.github.yitingzhiqi.trustscf.flink.iot;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Optional;

/**
 * Batch file format (stored in S3): UTF-8 NDJSON, one reading per line in leaf order, each line exactly
 * {@code {"eventId":"...","rawPayload":"<Base64>","signature":"<Base64>"}} followed by {@code \n}.
 * Only the signed bytes and their signature are stored: everything else (the reading's fields, the
 * leaf hashes, the root) is recomputed from them. iot-ingest's receive time is left out on purpose,
 * since a re-delivered reading would carry a different one and the file would stop being deterministic.
 */
public final class BatchFileCodec {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private BatchFileCodec() {
    }

    public static byte[] encode(List<TelemetryRecord> recordsInLeafOrder) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (TelemetryRecord r : recordsInLeafOrder) {
            String line = MAPPER.createObjectNode()
                    .put("eventId", r.eventId())
                    .put("rawPayload", r.rawPayload())
                    .put("signature", r.signature())
                    .toString();
            out.writeBytes(line.getBytes(StandardCharsets.UTF_8));
            out.write('\n');
        }
        return out.toByteArray();
    }

    /** Parses every non-empty line; a line that is not a valid reading becomes a {@link Line} without record. */
    public static List<Line> decode(byte[] file) {
        String[] lines = new String(file, StandardCharsets.UTF_8).split("\n", -1);
        List<Line> result = new ArrayList<>(lines.length);
        for (int i = 0; i < lines.length; i++) {
            if (!lines[i].isEmpty()) {
                result.add(new Line(i + 1, parseLine(lines[i])));
            }
        }
        return result;
    }

    private static Optional<TelemetryRecord> parseLine(String line) {
        try {
            JsonNode n = MAPPER.readTree(line);
            if (n == null || !n.isObject() || !n.path("eventId").isTextual() || !n.path("rawPayload").isTextual()
                    || !n.path("signature").isTextual()) {
                return Optional.empty();
            }
            String eventId = n.get("eventId").asText();
            return TelemetryRecords.fromPayload(Base64.getDecoder().decode(n.get("rawPayload").asText()),
                    n.get("signature").asText()).filter(r -> r.eventId().equals(eventId));
        } catch (IOException | IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    /** @param number 1-based line number in the file */
    public record Line(int number, Optional<TelemetryRecord> record) {
    }
}
