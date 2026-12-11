package io.github.yitingzhiqi.trustscf.flink.iot;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.util.Base64;
import java.util.Optional;
import org.apache.flink.api.common.functions.OpenContext;
import org.apache.flink.api.common.functions.RichFlatMapFunction;
import org.apache.flink.metrics.Counter;
import org.apache.flink.util.Collector;

/**
 * Parses the Kafka records iot-ingest writes ({@code <env>.trustscf.iot.telemetry}, schema version 1,
 * docs/iot/telemetry-messages.md section 3). The reading is taken from {@code rawPayload}, the bytes the
 * device signed; the decoded {@code reading.transportEnd} marker must match the signed marker.
 * Invalid records are dropped and counted
 * (metric {@code invalidRecords}) instead of failing the job: one bad record must not stop the stream.
 * The job parses inside the Kafka source ({@link TelemetryDeserializationSchema}); this operator form is
 * for streams that do not come from Kafka, such as the MiniCluster test.
 */
public class TelemetryEnvelopeParser extends RichFlatMapFunction<String, TelemetryRecord> {

    private static final long serialVersionUID = 1L;
    private static final ObjectMapper MAPPER = new ObjectMapper();
    static final int SCHEMA_VERSION = 1;

    private transient Counter invalidRecords;

    @Override
    public void open(OpenContext openContext) {
        invalidRecords = getRuntimeContext().getMetricGroup().counter("invalidRecords");
    }

    @Override
    public void flatMap(String value, Collector<TelemetryRecord> out) {
        Optional<TelemetryRecord> record = parse(value);
        if (record.isPresent()) {
            out.collect(record.get());
        } else if (invalidRecords != null) {
            invalidRecords.inc();
        }
    }

    /** Pure function for unit tests: empty when the envelope or the payload inside it is not valid. */
    static Optional<TelemetryRecord> parse(String json) {
        if (json == null || json.isBlank()) {
            return Optional.empty();
        }
        try {
            JsonNode n = MAPPER.readTree(json);
            if (n == null || !n.isObject()) {
                return Optional.empty();
            }
            JsonNode version = n.get("schemaVersion");
            JsonNode eventId = n.get("eventId");
            JsonNode raw = n.get("rawPayload");
            JsonNode signature = n.get("signature");
            if (version == null || !version.isInt() || version.asInt() != SCHEMA_VERSION
                    || eventId == null || !eventId.isTextual() || raw == null || !raw.isTextual()
                    || signature == null || !signature.isTextual()) {
                return Optional.empty();
            }
            JsonNode transportEnd = n.path("reading").path("transportEnd");
            if (!transportEnd.isMissingNode() && !transportEnd.isBoolean()) {
                return Optional.empty();
            }
            return TelemetryRecords.fromPayload(Base64.getDecoder().decode(raw.asText()), signature.asText())
                    // The envelope's id must name the signed reading, or the dedup key would lie.
                    .filter(r -> r.eventId().equals(eventId.asText()) && r.transportEnd() == transportEnd.booleanValue());
        } catch (IOException | IllegalArgumentException e) {
            return Optional.empty();
        }
    }
}
