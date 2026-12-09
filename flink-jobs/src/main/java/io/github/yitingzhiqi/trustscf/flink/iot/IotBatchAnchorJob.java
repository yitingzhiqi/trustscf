package io.github.yitingzhiqi.trustscf.flink.iot;

import com.clickhouse.data.ClickHouseFormat;
import java.time.Duration;
import org.apache.flink.api.common.eventtime.WatermarkStrategy;
import org.apache.flink.api.common.typeinfo.TypeInformation;
import org.apache.flink.connector.clickhouse.convertor.ClickHouseConvertor;
import org.apache.flink.connector.clickhouse.sink.ClickHouseAsyncSink;
import org.apache.flink.connector.clickhouse.sink.ClickHouseClientConfig;
import org.apache.flink.connector.kafka.source.KafkaSource;
import org.apache.flink.connector.kafka.source.enumerator.initializer.OffsetsInitializer;
import org.apache.flink.core.execution.CheckpointingMode;
import org.apache.flink.streaming.api.datastream.DataStream;
import org.apache.flink.streaming.api.datastream.SingleOutputStreamOperator;
import org.apache.flink.streaming.api.environment.StreamExecutionEnvironment;
import org.apache.flink.streaming.api.functions.sink.v2.DiscardingSink;
import org.apache.flink.streaming.api.windowing.assigners.TumblingEventTimeWindows;
import org.apache.flink.api.common.functions.OpenContext;
import org.apache.flink.api.common.functions.RichFlatMapFunction;
import org.apache.flink.metrics.Counter;
import org.apache.flink.util.Collector;
import org.apache.flink.util.OutputTag;
import org.apache.kafka.clients.consumer.OffsetResetStrategy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * T104: IoT telemetry from Kafka to per-batch Merkle roots on chain.
 *
 * <pre>
 * Kafka &lt;env&gt;.trustscf.iot.telemetry
 *   -> parse envelope in the source, read the signed payload (invalid: dropped, counted)
 *   -> event time = device timestamp; watermarks per Kafka partition, the source emits their minimum
 *   -+-> ClickHouse iot_telemetry_raw                     (every reading)
 *    +-> keyBy batchId -> tumbling event-time window      (late readings: counted, not anchored)
 *         -> dedupe, sort, Merkle root, batch file        (BatchAssembler)
 *         -> S3 put (if absent) -> ledger anchor          (BatchAnchorer)
 *         -> ClickHouse iot_batch_anchor
 * </pre>
 *
 * Delivery: at-least-once end to end, made idempotent by deterministic windows, the object store check,
 * the ledger's (key, hash) dedup and ReplacingMergeTree tables. See ADR-0012 and docs/iot/merkle-batches.md.
 */
public final class IotBatchAnchorJob {

    private static final Logger LOG = LoggerFactory.getLogger(IotBatchAnchorJob.class);

    /** Readings whose window had already fired. They are in iot_telemetry_raw but in no Merkle batch. */
    static final OutputTag<TelemetryRecord> LATE =
            new OutputTag<>("late-readings", TypeInformation.of(TelemetryRecord.class));

    private IotBatchAnchorJob() {
    }

    public static void main(String[] args) throws Exception {
        JobConfig config = JobConfig.fromEnv(System.getenv());
        LOG.info("Starting with {}", config);
        StreamExecutionEnvironment env = StreamExecutionEnvironment.getExecutionEnvironment();
        build(env, config, S3ObjectStore.factory(config.s3()), HttpLedgerClient.factory(config.ledger()), true);
        env.execute("trustscf-iot-batch-anchor");
    }

    /** Wires source, pipeline and sinks; the clients come in as factories so tests can swap them. */
    // OffsetResetStrategy is deprecated in kafka-clients 4.x, but the Kafka connector 5.1 API still takes it.
    @SuppressWarnings("deprecation")
    public static void build(StreamExecutionEnvironment env, JobConfig config, ClientFactory<ObjectStore> store,
            ClientFactory<LedgerClient> ledger, boolean verifyConnectivity) {
        env.enableCheckpointing(config.checkpointIntervalMs(), CheckpointingMode.AT_LEAST_ONCE);

        Settings settings = Settings.of(config);
        KafkaSource<TelemetryRecord> source = KafkaSource.<TelemetryRecord>builder()
                .setBootstrapServers(config.kafkaBootstrapServers())
                .setTopics(config.kafkaTopic())
                .setGroupId(config.kafkaGroupId())
                .setStartingOffsets(OffsetsInitializer.committedOffsets(OffsetResetStrategy.EARLIEST))
                .setValueOnlyDeserializer(new TelemetryDeserializationSchema())
                .build();
        // Watermarks in the source: one generator per Kafka partition (split), idleness per split.
        DataStream<TelemetryRecord> readings = env.fromSource(source, watermarks(settings), "kafka-telemetry")
                .uid("kafka-telemetry");

        Streams streams = pipeline(readings, settings, store, ledger);
        streams.readings().map(ClickHouseRows::raw).name("raw-to-jsoneachrow").uid("raw-to-jsoneachrow")
                .sinkTo(clickHouseSink(config, config.clickhouseRawTable(), verifyConnectivity))
                .name("clickhouse-raw").uid("clickhouse-raw");
        streams.anchors().map(ClickHouseRows::batch).name("batch-to-jsoneachrow").uid("batch-to-jsoneachrow")
                .sinkTo(clickHouseSink(config, config.clickhouseBatchTable(), verifyConnectivity))
                .name("clickhouse-batch").uid("clickhouse-batch");
    }

    /** Event time = device timestamp, bounded out-of-orderness; given to the source so it runs per partition. */
    public static WatermarkStrategy<TelemetryRecord> watermarks(Settings settings) {
        return WatermarkStrategy.<TelemetryRecord>forBoundedOutOfOrderness(settings.outOfOrderness())
                .withTimestampAssigner((r, previous) -> r.eventTime())
                .withIdleness(settings.idleness());
    }

    /**
     * Source- and sink-independent part of the job; runs on a local MiniCluster in the tests.
     *
     * @param readings parsed readings that already carry event time and watermarks
     */
    public static Streams pipeline(DataStream<TelemetryRecord> readings, Settings settings,
            ClientFactory<ObjectStore> store, ClientFactory<LedgerClient> ledger) {
        SingleOutputStreamOperator<MerkleBatch> batches = readings
                .keyBy(TelemetryRecord::batchId)
                .window(TumblingEventTimeWindows.of(settings.window()))
                .sideOutputLateData(LATE)
                .process(new MerkleWindowFunction()).name("merkle-batch").uid("merkle-batch");
        batches.getSideOutput(LATE)
                .flatMap(new LateReadingCounter())
                .name("late-readings").uid("late-readings")
                .sinkTo(new DiscardingSink<>()).name("late-readings-discard").uid("late-readings-discard");

        DataStream<BatchAnchorResult> anchors = batches
                .map(new AnchorBatchFunction(settings.env(), store, ledger)).name("store-and-anchor")
                .uid("store-and-anchor");
        return new Streams(readings, anchors);
    }

    static ClickHouseAsyncSink<String> clickHouseSink(JobConfig config, String table, boolean verifyConnectivity) {
        ClickHouseClientConfig client = new ClickHouseClientConfig(config.clickhouseUrl(), config.clickhouseUser(),
                config.clickhousePassword(), config.clickhouseDatabase(), table);
        return ClickHouseAsyncSink.<String>builder()
                .setElementConverter(new ClickHouseConvertor<>(String.class))
                .setClickHouseClientConfig(client)
                .setClickHouseFormat(ClickHouseFormat.JSONEachRow)
                .setVerifyConnectivity(verifyConnectivity)
                .setMaxBatchSize(500)
                .setMaxInFlightRequests(2)
                .setMaxBufferedRequests(10_000)
                .setMaxBatchSizeInBytes(4L * 1024 * 1024)
                .setMaxTimeInBufferMS(1_000)
                .setMaxRecordSizeInBytes(64L * 1024)
                .build();
    }

    /** What the pipeline needs from {@link JobConfig}; small enough to build by hand in tests. */
    public record Settings(String env, Duration window, Duration outOfOrderness, Duration idleness) {
        static Settings of(JobConfig c) {
            return new Settings(c.env(), c.window(), c.outOfOrderness(), c.idleness());
        }
    }

    /** Counts late readings (metric {@code lateReadings}) and drops them; they stay in iot_telemetry_raw. */
    static final class LateReadingCounter extends RichFlatMapFunction<TelemetryRecord, TelemetryRecord> {
        private static final long serialVersionUID = 1L;
        private transient Counter late;

        @Override
        public void open(OpenContext openContext) {
            late = getRuntimeContext().getMetricGroup().counter("lateReadings");
        }

        @Override
        public void flatMap(TelemetryRecord r, Collector<TelemetryRecord> out) {
            late.inc();
        }
    }

    public record Streams(DataStream<TelemetryRecord> readings, DataStream<BatchAnchorResult> anchors) {
    }
}
