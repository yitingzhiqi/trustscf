package io.github.yitingzhiqi.trustscf.flink.spike;

import com.clickhouse.data.ClickHouseFormat;
import org.apache.flink.api.common.eventtime.WatermarkStrategy;
import org.apache.flink.api.common.serialization.SimpleStringSchema;
import org.apache.flink.connector.clickhouse.convertor.ClickHouseConvertor;
import org.apache.flink.connector.clickhouse.sink.ClickHouseAsyncSink;
import org.apache.flink.connector.clickhouse.sink.ClickHouseClientConfig;
import org.apache.flink.connector.kafka.source.KafkaSource;
import org.apache.flink.connector.kafka.source.enumerator.initializer.OffsetsInitializer;
import org.apache.flink.core.execution.CheckpointingMode;
import org.apache.flink.streaming.api.datastream.DataStream;
import org.apache.flink.streaming.api.environment.StreamExecutionEnvironment;
import org.apache.kafka.clients.consumer.OffsetResetStrategy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * T007 minimal link: Kafka (raw JSON) to ClickHouse ({@code iot_telemetry_raw}), no business logic.
 *
 * <p>Delivery: at-least-once end to end. Kafka offsets are committed on checkpoints; the ClickHouse
 * sink may write a batch twice after a failure. Duplicates are removed by the table engine
 * ({@code ReplacingMergeTree} ordered by {@code (device_id, event_id)}), which is the idempotency the project
 * rules require for every consumer.
 */
public final class IotTelemetryJob {

    private static final Logger LOG = LoggerFactory.getLogger(IotTelemetryJob.class);

    private IotTelemetryJob() {
    }

    public static void main(String[] args) throws Exception {
        JobConfig config = JobConfig.fromEnv(System.getenv());
        LOG.info("Starting with {}", config);

        StreamExecutionEnvironment env = StreamExecutionEnvironment.getExecutionEnvironment();
        build(env, config);
        env.execute("trustscf-iot-telemetry-spike");
    }

    /** Wires source, pipeline and sink; separated from {@link #main} so the IT can run it on a MiniCluster. */
    // OffsetResetStrategy is deprecated in kafka-clients 4.x, but the Kafka connector 5.1 API still takes it.
    @SuppressWarnings("deprecation")
    public static void build(StreamExecutionEnvironment env, JobConfig config) {
        env.enableCheckpointing(config.checkpointIntervalMs(), CheckpointingMode.AT_LEAST_ONCE);

        KafkaSource<String> source = KafkaSource.<String>builder()
                .setBootstrapServers(config.kafkaBootstrapServers())
                .setTopics(config.kafkaTopic())
                .setGroupId(config.kafkaGroupId())
                .setStartingOffsets(OffsetsInitializer.committedOffsets(OffsetResetStrategy.EARLIEST))
                .setValueOnlyDeserializer(new SimpleStringSchema())
                .build();

        DataStream<String> raw = env.fromSource(source, WatermarkStrategy.noWatermarks(), "kafka-telemetry")
                .uid("kafka-telemetry");
        pipeline(raw).sinkTo(clickHouseSink(config, true)).name("clickhouse-telemetry").uid("clickhouse-telemetry");
    }

    /** Source-independent part of the job: parse, validate, format. Unit-tested on a local MiniCluster. */
    public static DataStream<String> pipeline(DataStream<String> raw) {
        return raw.flatMap(new TelemetryParser()).name("parse-validate").uid("parse-validate")
                .map(new ClickHouseRowFormatter()).name("to-jsoneachrow").uid("to-jsoneachrow");
    }

    /**
     * @param verifyConnectivity when true (production), building the sink pings ClickHouse, so a wrong
     *     URL or password fails at submission instead of after the first batch
     */
    static ClickHouseAsyncSink<String> clickHouseSink(JobConfig config, boolean verifyConnectivity) {
        ClickHouseClientConfig client = new ClickHouseClientConfig(
                config.clickhouseUrl(),
                config.clickhouseUser(),
                config.clickhousePassword(),
                config.clickhouseDatabase(),
                config.clickhouseTable());
        return ClickHouseAsyncSink.<String>builder()
                .setElementConverter(new ClickHouseConvertor<>(String.class))
                .setClickHouseClientConfig(client)
                .setClickHouseFormat(ClickHouseFormat.JSONEachRow)
                .setVerifyConnectivity(verifyConnectivity)
                // Small, frequent batches: ClickHouse prefers fewer, larger inserts, but the spike
                // favours latency. P1 tunes these with the load-test baseline (T012).
                .setMaxBatchSize(500)
                .setMaxInFlightRequests(2)
                .setMaxBufferedRequests(10_000)
                .setMaxBatchSizeInBytes(4L * 1024 * 1024)
                .setMaxTimeInBufferMS(1_000)
                .setMaxRecordSizeInBytes(64L * 1024)
                .build();
    }
}
