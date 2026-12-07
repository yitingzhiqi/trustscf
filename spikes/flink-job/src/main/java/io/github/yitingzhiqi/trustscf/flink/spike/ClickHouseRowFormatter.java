package io.github.yitingzhiqi.trustscf.flink.spike;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import org.apache.flink.api.common.functions.MapFunction;

/**
 * Formats a reading as one {@code JSONEachRow} line for table {@code iot_telemetry_raw}
 * (see {@code clickhouse/iot_telemetry_raw.sql}). Column names are snake_case like the table;
 * Jackson does the escaping.
 */
public class ClickHouseRowFormatter implements MapFunction<TelemetryEvent, String> {

    private static final long serialVersionUID = 1L;
    private static final ObjectMapper MAPPER = new ObjectMapper();
    /** DateTime64(3, 'UTC') text form; unambiguous, unlike a bare number. */
    static final DateTimeFormatter CLICKHOUSE_TIME =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS").withZone(ZoneOffset.UTC);

    @Override
    public String map(TelemetryEvent e) {
        ObjectNode row = MAPPER.createObjectNode()
                .put("event_id", e.eventId())
                .put("device_id", e.deviceId())
                .put("batch_id", e.batchId())
                .put("event_time", CLICKHOUSE_TIME.format(Instant.ofEpochMilli(e.eventTime())))
                .put("temperature_c", e.temperatureC())
                .put("humidity_pct", e.humidityPct());
        return row.toString();
    }
}
