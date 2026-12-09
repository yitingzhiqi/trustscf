package io.github.yitingzhiqi.trustscf.flink.iot;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;

/**
 * {@code JSONEachRow} lines for the two ClickHouse tables (src/main/resources/clickhouse). Column names are
 * snake_case like the tables; Jackson does the escaping. Both tables follow the T007 convention:
 * {@code ReplacingMergeTree} ordered by the idempotency key, so at-least-once re-inserts collapse.
 */
public final class ClickHouseRows {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    /** DateTime64(3, 'UTC') text form; unambiguous, unlike a bare number. */
    static final DateTimeFormatter CLICKHOUSE_TIME =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS").withZone(ZoneOffset.UTC);

    private ClickHouseRows() {
    }

    /** Table {@code iot_telemetry_raw} (T007 layout), key {@code (device_id, event_id)}. */
    public static String raw(TelemetryRecord r) {
        return MAPPER.createObjectNode()
                .put("event_id", r.eventId())
                .put("device_id", r.deviceId())
                .put("batch_id", r.batchId())
                .put("event_time", time(r.eventTime()))
                .put("temperature_c", r.temperatureC())
                .put("humidity_pct", r.humidityPct())
                .toString();
    }

    /** Table {@code iot_batch_anchor}, key {@code (batch_id, window_start)}. */
    public static String batch(BatchAnchorResult a) {
        MerkleBatch b = a.batch();
        ObjectNode row = MAPPER.createObjectNode()
                .put("batch_id", b.batchId())
                .put("window_start", time(b.windowStart()))
                .put("window_end", time(b.windowEnd()))
                .put("anchor_key", a.anchorKey())
                .put("object_key", a.objectKey())
                .put("merkle_root", b.merkleRoot())
                .put("leaf_count", b.leafCount())
                .put("device_count", b.deviceCount())
                .put("duplicate_count", b.duplicateCount())
                .put("conflicting_duplicate_count", b.conflictingDuplicateCount())
                .put("temperature_min", b.temperatureMin())
                .put("temperature_max", b.temperatureMax())
                .put("temperature_avg", b.temperatureAvg())
                .put("humidity_min", b.humidityMin())
                .put("humidity_max", b.humidityMax())
                .put("humidity_avg", b.humidityAvg())
                .put("excursion_count", b.excursionCount())
                .put("anchor_status", a.anchorStatus());
        row.put("ledger_message_id", a.ledgerMessageId());
        row.put("tx_hash", a.txHash());
        row.put("error_code", a.errorCode());
        return row.toString();
    }

    private static String time(long epochMs) {
        return CLICKHOUSE_TIME.format(Instant.ofEpochMilli(epochMs));
    }
}
