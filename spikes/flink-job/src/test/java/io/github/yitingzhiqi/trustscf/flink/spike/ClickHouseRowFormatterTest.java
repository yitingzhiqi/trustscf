package io.github.yitingzhiqi.trustscf.flink.spike;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class ClickHouseRowFormatterTest {

    @Test
    void writesOneJsonEachRowLineWithUtcMillis() {
        String row = new ClickHouseRowFormatter()
                .map(new TelemetryEvent("E-1", "DEV-001", "B-1", 1765134000123L, 4.5, 85.0));

        assertThat(row).isEqualTo("{\"event_id\":\"E-1\",\"device_id\":\"DEV-001\",\"batch_id\":\"B-1\","
                + "\"event_time\":\"2025-12-07 19:00:00.123\",\"temperature_c\":4.5,\"humidity_pct\":85.0}");
        assertThat(row).doesNotContain("\n");
    }
}
