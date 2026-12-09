package io.github.yitingzhiqi.trustscf.flink.iot;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import org.junit.jupiter.api.Test;

class ClickHouseRowsTest {

    @Test
    void rawRowUsesTheT007Columns() {
        TelemetryRecord r = Readings.record("DEV-000001", "BATCH-00000", 42,
                Instant.parse("2026-12-09T08:00:00.123Z"), 4.37);
        assertThat(ClickHouseRows.raw(r)).isEqualTo("{\"event_id\":\"DEV-000001:42\",\"device_id\":\"DEV-000001\","
                + "\"batch_id\":\"BATCH-00000\",\"event_time\":\"2026-12-09 08:00:00.123\",\"temperature_c\":4.37,"
                + "\"humidity_pct\":88.1}");
    }

    @Test
    void batchRowCarriesAggregatesAndAnchor() {
        MerkleBatch b = BatchAssembler.assemble("BATCH-00000", BatchAssemblerTest.START, BatchAssemblerTest.END,
                BatchAssemblerTest.sample());
        String row = ClickHouseRows.batch(new BatchAnchorResult(b, "IOT:dev:BATCH-00000:20261209T0800Z",
                "iot-batches/dev/BATCH-00000/20261209T0800Z.ndjson", "PENDING", 9L, null, "LEDGER.CHAIN_UNAVAILABLE"));
        assertThat(row).startsWith("{\"batch_id\":\"BATCH-00000\",\"window_start\":\"2026-12-09 08:00:00.000\","
                + "\"window_end\":\"2026-12-09 08:10:00.000\"")
                .contains("\"merkle_root\":\"" + b.merkleRoot() + "\"", "\"leaf_count\":33", "\"device_count\":3",
                        "\"excursion_count\":3", "\"anchor_status\":\"PENDING\"", "\"ledger_message_id\":9",
                        "\"tx_hash\":null", "\"error_code\":\"LEDGER.CHAIN_UNAVAILABLE\"");
    }
}
