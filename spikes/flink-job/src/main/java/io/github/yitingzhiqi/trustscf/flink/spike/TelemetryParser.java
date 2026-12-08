package io.github.yitingzhiqi.trustscf.flink.spike;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.Optional;
import java.util.regex.Pattern;
import org.apache.flink.api.common.functions.OpenContext;
import org.apache.flink.api.common.functions.RichFlatMapFunction;
import org.apache.flink.metrics.Counter;
import org.apache.flink.util.Collector;

/**
 * Parses and validates raw Kafka JSON. Invalid records are dropped and counted (metric
 * {@code invalidRecords}) instead of failing the job: one bad device must not stop the stream.
 * A dead-letter topic replaces the counter in P1.
 */
public class TelemetryParser extends RichFlatMapFunction<String, TelemetryEvent> {

    private static final long serialVersionUID = 1L;
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_-]{0,63}");

    static final double MIN_TEMPERATURE_C = -60;
    static final double MAX_TEMPERATURE_C = 80;
    /**
     * Last instant the sink column {@code DateTime64(3, 'UTC')} can hold (ClickHouse range ends at
     * 2299-12-31). A later timestamp would poison the whole insert batch, so it is dropped here.
     */
    static final long MAX_EVENT_TIME_MS = Instant.parse("2299-12-31T23:59:59.999Z").toEpochMilli();

    private transient Counter invalidRecords;

    @Override
    public void open(OpenContext openContext) {
        invalidRecords = getRuntimeContext().getMetricGroup().counter("invalidRecords");
    }

    @Override
    public void flatMap(String value, Collector<TelemetryEvent> out) {
        Optional<TelemetryEvent> event = parse(value);
        if (event.isPresent()) {
            out.collect(event.get());
        } else if (invalidRecords != null) {
            invalidRecords.inc();
        }
    }

    /** Pure function for unit tests: empty when the record is malformed or out of range. */
    static Optional<TelemetryEvent> parse(String json) {
        if (json == null || json.isBlank()) {
            return Optional.empty();
        }
        try {
            JsonNode n = MAPPER.readTree(json);
            if (n == null || !n.isObject()) {
                return Optional.empty();
            }
            String eventId = text(n, "eventId");
            String deviceId = text(n, "deviceId");
            String batchId = text(n, "batchId");
            JsonNode time = n.get("eventTime");
            JsonNode temp = n.get("temperatureC");
            JsonNode hum = n.get("humidityPct");
            if (!isId(eventId) || !isId(deviceId) || !isId(batchId)
                    || time == null || !time.canConvertToLong() || !time.isIntegralNumber()
                    || temp == null || !temp.isNumber() || hum == null || !hum.isNumber()) {
                return Optional.empty();
            }
            long eventTime = time.asLong();
            double temperature = temp.asDouble();
            double humidity = hum.asDouble();
            if (eventTime <= 0 || eventTime > MAX_EVENT_TIME_MS
                    || temperature < MIN_TEMPERATURE_C || temperature > MAX_TEMPERATURE_C
                    || humidity < 0 || humidity > 100) {
                return Optional.empty();
            }
            return Optional.of(new TelemetryEvent(eventId, deviceId, batchId, eventTime, temperature, humidity));
        } catch (java.io.IOException e) {
            return Optional.empty();
        }
    }

    private static String text(JsonNode n, String field) {
        JsonNode v = n.get(field);
        return v != null && v.isTextual() ? v.asText() : null;
    }

    private static boolean isId(String value) {
        return value != null && ID.matcher(value).matches();
    }
}
