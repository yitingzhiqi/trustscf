package io.github.yitingzhiqi.trustscf.flink.iot;

import java.nio.charset.StandardCharsets;
import java.util.Optional;
import org.apache.flink.api.common.serialization.DeserializationSchema;
import org.apache.flink.api.common.typeinfo.TypeInformation;
import org.apache.flink.metrics.Counter;
import org.apache.flink.util.Collector;

/**
 * Parses telemetry inside the Kafka source (rules in {@link TelemetryEnvelopeParser#parse}), so the source can
 * assign event time and generate watermarks <b>per Kafka partition</b> and emit their minimum. A watermark made
 * after the source would merge all partitions into one maximum: while catching up on a backlog, a partition
 * that is ahead would close a window that another partition still holds readings for. Invalid records are
 * dropped and counted (metric {@code invalidRecords}).
 */
public class TelemetryDeserializationSchema implements DeserializationSchema<TelemetryRecord> {

    private static final long serialVersionUID = 1L;

    private transient Counter invalidRecords;

    @Override
    public void open(InitializationContext context) {
        invalidRecords = context.getMetricGroup().counter("invalidRecords");
    }

    @Override
    public TelemetryRecord deserialize(byte[] message) {
        throw new UnsupportedOperationException("Use deserialize(byte[], Collector): invalid records emit nothing");
    }

    @Override
    public void deserialize(byte[] message, Collector<TelemetryRecord> out) {
        Optional<TelemetryRecord> record = message == null ? Optional.empty()
                : TelemetryEnvelopeParser.parse(new String(message, StandardCharsets.UTF_8));
        if (record.isPresent()) {
            out.collect(record.get());
        } else if (invalidRecords != null) {
            invalidRecords.inc();
        }
    }

    @Override
    public boolean isEndOfStream(TelemetryRecord next) {
        return false;
    }

    @Override
    public TypeInformation<TelemetryRecord> getProducedType() {
        return TypeInformation.of(TelemetryRecord.class);
    }
}
