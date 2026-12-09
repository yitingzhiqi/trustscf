package io.github.yitingzhiqi.trustscf.flink.iot;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.apache.flink.util.Collector;
import org.junit.jupiter.api.Test;

class TelemetryDeserializationSchemaTest {

    @Test
    void emitsValidReadingsAndNothingForInvalidOnes() {
        var schema = new TelemetryDeserializationSchema();
        List<TelemetryRecord> out = new ArrayList<>();
        Collector<TelemetryRecord> collector = new Collector<>() {
            @Override
            public void collect(TelemetryRecord record) {
                out.add(record);
            }

            @Override
            public void close() {
            }
        };
        String payload = Readings.payload("DEV-000001", "BATCH-00000", 1, Instant.parse("2026-12-09T08:00:00Z"), 4.0);
        schema.deserialize(Readings.envelope(payload).getBytes(StandardCharsets.UTF_8), collector);
        schema.deserialize("not json".getBytes(StandardCharsets.UTF_8), collector);
        schema.deserialize(null, collector);

        assertThat(out).singleElement().extracting(TelemetryRecord::eventId).isEqualTo("DEV-000001:1");
        assertThat(schema.isEndOfStream(out.getFirst())).isFalse();
        assertThat(schema.getProducedType().getTypeClass()).isEqualTo(TelemetryRecord.class);
    }
}
