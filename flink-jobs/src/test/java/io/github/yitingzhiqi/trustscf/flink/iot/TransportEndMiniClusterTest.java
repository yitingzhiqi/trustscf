package io.github.yitingzhiqi.trustscf.flink.iot;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.apache.flink.api.common.eventtime.Watermark;
import org.apache.flink.api.common.eventtime.WatermarkGenerator;
import org.apache.flink.api.common.eventtime.WatermarkOutput;
import org.apache.flink.api.common.eventtime.WatermarkStrategy;
import org.apache.flink.configuration.Configuration;
import org.apache.flink.streaming.api.environment.StreamExecutionEnvironment;
import org.junit.jupiter.api.Test;

class TransportEndMiniClusterTest {

    private static final Instant T0 = Instant.parse("2026-12-09T08:00:00Z");
    private static final long WINDOW_MS = 600_000;
    private static final String BATCH = "BATCH-END";
    private static final IotBatchAnchorJob.Settings SETTINGS = new IotBatchAnchorJob.Settings("dev",
            Duration.ofMillis(WINDOW_MS), Duration.ofMinutes(2), Duration.ofMinutes(1));

    @Test
    void closesFinalWindowWhenBothDevicesEndAndReplaysToTheSameRoot() throws Exception {
        String a = reading("DEV-A", 1, 1);
        String b = reading("DEV-B", 1, 2);
        String endA = end("DEV-A", 2, 30);
        String endB = end("DEV-B", 2, 31);
        String name = "end-replay-" + System.nanoTime();
        var first = run(name, List.of(a, b, endA, endB));
        assertThat(first).singleElement().satisfies(r -> assertBatch(r, 0, a, b, endA, endB));
        assertThat(TransportEndTestMetrics.count("windowsClosedByTransportEnd")).isEqualTo(1);

        // Both devices appear before either end signal. Preserve order within each device on replay.
        var replay = run(name, List.of(b, a, endB, endA));
        assertThat(replay).singleElement().satisfies(r -> assertBatch(r, 0, a, b, endA, endB));
        assertThat(InMemoryObjectStore.shared(name).puts.get()).isEqualTo(1);
        assertThat(InMemoryLedger.shared(name).anchors).hasSize(1);
    }

    @Test
    void waitsForWatermarkWhenOnlyOneDeviceEndsAndTheOtherKeepsReporting() throws Exception {
        String a = reading("DEV-A", 1, 1);
        String b = reading("DEV-B", 1, 2);
        String endA = end("DEV-A", 2, 30);
        String nextB = reading("DEV-B", 2, 31);
        var rows = run("end-partial-" + System.nanoTime(), List.of(a, b, endA, nextB, watermark()));
        assertThat(rows).singleElement().satisfies(r -> assertBatch(r, 0, a, b, endA, nextB));
        assertThat(TransportEndTestMetrics.count("windowsClosedByTransportEnd")).isZero();
    }

    @Test
    void signalsCloseThePreviousWindowWithoutAddingLeavesOrCreatingEmptyBatches() throws Exception {
        String a = reading("DEV-A", 1, 580);
        String b = reading("DEV-B", 1, 581);
        String firstA = reading("DEV-A", 2, 600);
        String firstB = reading("DEV-B", 2, 600);
        String endA = end("DEV-A", 3, 601);
        String endB = end("DEV-B", 3, 602);
        var rows = run("end-previous-" + System.nanoTime(), List.of(a, b, firstA, firstB, endA, endB));
        assertThat(rows).hasSize(2);
        var previous = rows.stream().filter(r -> r.batch().windowStart() == T0.toEpochMilli()).findFirst().orElseThrow();
        var last = rows.stream().filter(r -> r.batch().windowStart() != T0.toEpochMilli()).findFirst().orElseThrow();
        assertBatch(previous, 0, a, b);
        assertBatch(last, 600, firstA, firstB, endA, endB);
        assertThat(TransportEndTestMetrics.count("windowsClosedByTransportEnd")).isEqualTo(2);

        // Ending just inside a new window also creates a signal-only copy in its empty predecessor.
        var emptyPredecessor = run("end-empty-" + System.nanoTime(), List.of(endA));
        assertThat(emptyPredecessor).singleElement().satisfies(r -> assertBatch(r, 600, endA));
        assertThat(TransportEndTestMetrics.count("windowsClosedByTransportEnd")).isEqualTo(1);
    }

    @Test
    void firstReadingFromAnUnseenDeviceAfterCloseIsDroppedAndAfterCleanupReadingsAreLate() throws Exception {
        String a = reading("DEV-A", 1, 1);
        String endA = end("DEV-A", 2, 30);
        // Known limitation: a delayed partition has not yet shown either device to this window.
        String beforeCleanup = reading("DEV-B", 1, 21);
        String afterCleanup = reading("DEV-C", 1, 22);
        var rows = run("end-late-" + System.nanoTime(), List.of(a, endA, beforeCleanup, watermark(), afterCleanup));
        assertThat(rows).singleElement().satisfies(r -> assertBatch(r, 0, a, endA));
        assertThat(TransportEndTestMetrics.count("windowsClosedByTransportEnd")).isEqualTo(1);
        assertThat(TransportEndTestMetrics.count("readingsAfterTransportEnd")).isEqualTo(1);
        assertThat(TransportEndTestMetrics.count("lateReadings")).isEqualTo(1);
    }

    private static void assertBatch(BatchAnchorResult result, long windowOffsetSeconds, String... input) {
        long start = T0.plusSeconds(windowOffsetSeconds).toEpochMilli();
        var readings = List.of(input).stream().map(TelemetryEnvelopeParser::parse).map(r -> r.orElseThrow()).toList();
        var expected = BatchAssembler.assemble(BATCH, start, start + WINDOW_MS, readings);
        assertThat(result.anchorStatus()).isEqualTo("SUCCEEDED");
        assertThat(result.batch().windowStart()).isEqualTo(start);
        assertThat(result.batch().merkleRoot()).isEqualTo(expected.merkleRoot());
        assertThat(result.batch().leafCount()).isEqualTo(input.length);
    }

    private static List<BatchAnchorResult> run(String name, List<String> input) throws Exception {
        TransportEndTestMetrics.reset();
        var config = new Configuration();
        config.setString("metrics.reporter.transport-test.factory.class", TransportEndTestMetrics.class.getName());
        var env = StreamExecutionEnvironment.createLocalEnvironment(1, config);
        var readings = env.fromData(input).flatMap(new TelemetryEnvelopeParser())
                .assignTimestampsAndWatermarks(WatermarkStrategy
                        .<TelemetryRecord>forGenerator(ctx -> new TestWatermarks())
                        .withTimestampAssigner((r, previous) -> r.eventTime()));
        return IotBatchAnchorJob.pipeline(readings, SETTINGS, InMemoryObjectStore.sharedFactory(name),
                InMemoryLedger.sharedFactory(name)).anchors().executeAndCollect(10).stream()
                .filter(r -> r.batch().batchId().equals(BATCH)).toList();
    }

    private static String reading(String device, long seq, long seconds) {
        return Readings.envelope(Readings.payload(device, BATCH, seq, T0.plusSeconds(seconds), 4.0));
    }

    private static String end(String device, long seq, long seconds) {
        return Readings.envelope(Readings.endPayload(device, BATCH, seq, T0.plusSeconds(seconds), 4.1));
    }

    private static String watermark() {
        return Readings.envelope(Readings.payload("DEV-WM", "WATERMARK", 1, T0.plusSeconds(900), 4.0));
    }

    private static final class TestWatermarks implements WatermarkGenerator<TelemetryRecord> {
        @Override
        public void onEvent(TelemetryRecord event, long timestamp, WatermarkOutput output) {
            if (event.batchId().equals("WATERMARK")) {
                output.emitWatermark(new Watermark(timestamp - SETTINGS.outOfOrderness().toMillis() - 1));
            }
        }

        @Override
        public void onPeriodicEmit(WatermarkOutput output) {
            // Advance only on the explicit event, or at the bounded source's end of input.
        }
    }
}
