package io.github.yitingzhiqi.trustscf.flink.iot;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.stream.Collectors;
import org.apache.flink.streaming.api.environment.StreamExecutionEnvironment;
import org.junit.jupiter.api.Test;

/**
 * Runs the real pipeline on Flink's in-process MiniCluster with in-memory store and ledger: proves the job
 * graph builds, serializes and executes on JDK 21, that windows produce the same roots as
 * {@link BatchAssembler}, and that a full replay of the input changes nothing.
 */
class PipelineMiniClusterTest {

    private static final Instant T0 = Instant.parse("2026-12-09T08:00:00Z");
    private static final IotBatchAnchorJob.Settings SETTINGS = new IotBatchAnchorJob.Settings("dev",
            Duration.ofMinutes(10), Duration.ofMinutes(2), Duration.ofMinutes(1));

    @Test
    void runsOnJdk21() {
        assertThat(Runtime.version().feature()).isEqualTo(21);
    }

    @Test
    void anchorsOneRootPerBatchWindowAndReplaysIdempotently() throws Exception {
        List<String> payloads = new ArrayList<>();
        // Two batches; batch 0 spans two 10-minute windows, batch 1 one window.
        for (int seq = 1; seq <= 20; seq++) {
            payloads.add(Readings.payload("DEV-000001", "BATCH-00000", seq, T0.plusSeconds(seq * 50L), 4.0 + seq / 10.0));
            payloads.add(Readings.payload("DEV-000002", "BATCH-00000", seq, T0.plusSeconds(seq * 50L + 1), 5.0));
            payloads.add(Readings.payload("DEV-000003", "BATCH-00001", seq, T0.plusSeconds(seq * 20L), 6.0));
        }
        List<String> input = new ArrayList<>(payloads.stream().map(Readings::envelope).toList());
        input.add(input.get(3));          // re-delivered by iot-ingest
        input.add("garbage");             // dropped by the parser

        String name = "pipeline-" + System.nanoTime();
        List<BatchAnchorResult> first = run(input, name);

        assertThat(first).hasSize(3).allSatisfy(r -> assertThat(r.anchorStatus()).isEqualTo("SUCCEEDED"));
        Map<String, BatchAnchorResult> byKey = first.stream()
                .collect(Collectors.toMap(BatchAnchorResult::anchorKey, r -> r));
        assertThat(byKey).containsOnlyKeys("IOT:dev:BATCH-00000:20261209T0800Z", "IOT:dev:BATCH-00000:20261209T0810Z",
                "IOT:dev:BATCH-00001:20261209T0800Z");
        BatchAnchorResult w0 = byKey.get("IOT:dev:BATCH-00000:20261209T0800Z");
        assertThat(w0.batch().leafCount()).isEqualTo(22);       // seq 1..11 (t < 600 s) on two devices
        assertThat(w0.batch().duplicateCount()).isEqualTo(1);
        assertThat(byKey.get("IOT:dev:BATCH-00001:20261209T0800Z").batch().leafCount()).isEqualTo(20);

        List<TelemetryRecord> expectedW0 = payloads.stream().map(Readings::envelope)
                .map(e -> TelemetryEnvelopeParser.parse(e).orElseThrow())
                .filter(r -> r.batchId().equals("BATCH-00000") && r.eventTime() < T0.plusSeconds(600).toEpochMilli())
                .toList();
        assertThat(w0.batch().merkleRoot()).isEqualTo(BatchAssembler.assemble("BATCH-00000", T0.toEpochMilli(),
                T0.plusSeconds(600).toEpochMilli(), expectedW0).merkleRoot());

        InMemoryObjectStore store = InMemoryObjectStore.shared(name);
        InMemoryLedger ledger = InMemoryLedger.shared(name);
        assertThat(store.objects).hasSize(3);
        assertThat(ledger.anchors).hasSize(3).containsEntry(w0.anchorKey(), w0.batch().merkleRoot());
        int puts = store.puts.get();

        // Replay everything in another order, as after a restart from an old offset.
        List<String> shuffled = new ArrayList<>(input);
        Collections.shuffle(shuffled, new Random(7));
        List<BatchAnchorResult> replay = run(shuffled, name);

        assertThat(replay).hasSize(3).allSatisfy(r -> {
            assertThat(r.anchorStatus()).isEqualTo("SUCCEEDED");
            assertThat(r.batch().merkleRoot()).isEqualTo(byKey.get(r.anchorKey()).batch().merkleRoot());
        });
        assertThat(store.puts.get()).isEqualTo(puts);
        assertThat(ledger.anchors).hasSize(3);

        // And the verifier agrees with what the job stored and anchored.
        var report = new BatchVerifier("dev", store, ledger).verify("BATCH-00000", T0.toEpochMilli(), 600_000);
        assertThat(report.status()).isEqualTo(BatchVerifier.Status.MATCH);
    }

    private static List<BatchAnchorResult> run(List<String> input, String name) throws Exception {
        StreamExecutionEnvironment env = StreamExecutionEnvironment.createLocalEnvironment(2);
        var readings = env.fromData(input).flatMap(new TelemetryEnvelopeParser())
                .assignTimestampsAndWatermarks(IotBatchAnchorJob.watermarks(SETTINGS));
        return IotBatchAnchorJob.pipeline(readings, SETTINGS, InMemoryObjectStore.sharedFactory(name),
                InMemoryLedger.sharedFactory(name)).anchors().executeAndCollect(10);
    }
}
