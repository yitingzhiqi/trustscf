package io.github.yitingzhiqi.trustscf.flink.iot;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

class BatchVerifierTest {

    private static final long START = BatchAssemblerTest.START;
    private static final long WINDOW = 600_000;
    private static final String KEY = "iot-batches/dev/BATCH-00000/20261209T0800Z.ndjson";

    private final InMemoryObjectStore store = new InMemoryObjectStore();
    private final InMemoryLedger ledger = new InMemoryLedger();
    private final BatchVerifier verifier = new BatchVerifier("dev", store, ledger);
    private MerkleBatch batch;

    @BeforeEach
    void anchorOneBatch() {
        batch = BatchAssembler.assemble("BATCH-00000", START, START + WINDOW, BatchAssemblerTest.sample());
        new BatchAnchorer("dev", store, ledger).anchor(batch);
    }

    @Test
    void untouchedFileMatchesTheChain() {
        BatchVerifier.Report report = verifier.verify("BATCH-00000", START, WINDOW);
        assertThat(report.status()).isEqualTo(BatchVerifier.Status.MATCH);
        assertThat(report.recomputedRoot()).isEqualTo(batch.merkleRoot()).isEqualTo(report.onChainRoot());
        assertThat(report.readings()).isEqualTo(33);
        assertThat(report.problems()).isEmpty();
    }

    static List<Integer> everyLine() {
        List<Integer> lines = new ArrayList<>();
        for (int i = 0; i < 33; i++) {
            lines.add(i);
        }
        return lines;
    }

    /** Acceptance: changing any single reading in the stored original is detected. */
    @ParameterizedTest
    @MethodSource("everyLine")
    void changingAnyOneReadingIsAMismatch(int index) {
        rewriteLine(index, line -> {
            String payload = payloadOf(line);
            String forged = payload.replaceFirst("\"temperature\":([0-9.]+)", "\"temperature\":12.34");
            return line.replace(b64(payload), b64(forged));
        });

        BatchVerifier.Report report = verifier.verify("BATCH-00000", START, WINDOW);

        assertThat(report.status()).isEqualTo(BatchVerifier.Status.MISMATCH);
        assertThat(report.recomputedRoot()).isNotEqualTo(report.onChainRoot());
    }

    @Test
    void forgedSignatureIsAMismatch() {
        rewriteLine(3, line -> line.replaceFirst("\"signature\":\"[^\"]+\"", "\"signature\":\""
                + Readings.sign("something else") + "\""));
        assertThat(verifier.verify("BATCH-00000", START, WINDOW).status()).isEqualTo(BatchVerifier.Status.MISMATCH);
    }

    @Test
    void removedReadingIsAMismatch() {
        List<String> lines = lines();
        lines.remove(10);
        write(lines);
        assertThat(verifier.verify("BATCH-00000", START, WINDOW).status()).isEqualTo(BatchVerifier.Status.MISMATCH);
    }

    @Test
    void addedReadingIsAMismatch() {
        List<String> lines = lines();
        TelemetryRecord extra = Readings.record("DEV-000004", "BATCH-00000", 1, Instant.ofEpochMilli(START + 1), 4);
        lines.add(new String(BatchFileCodec.encode(List.of(extra)), StandardCharsets.UTF_8).strip());
        write(lines);
        assertThat(verifier.verify("BATCH-00000", START, WINDOW).status()).isEqualTo(BatchVerifier.Status.MISMATCH);
    }

    @Test
    void reorderedLinesStillMatch() {
        List<String> lines = lines();
        Collections.reverse(lines);
        write(lines);
        assertThat(verifier.verify("BATCH-00000", START, WINDOW).status()).isEqualTo(BatchVerifier.Status.MATCH);
    }

    @Test
    void unreadableLineIsReportedAndMismatches() {
        rewriteLine(0, line -> "{not json");
        BatchVerifier.Report report = verifier.verify("BATCH-00000", START, WINDOW);
        assertThat(report.status()).isEqualTo(BatchVerifier.Status.MISMATCH);
        assertThat(report.problems()).containsExactly("line 1: not a valid signed reading");
    }

    @Test
    void readingFromAnotherBatchOrWindowIsReported() {
        rewriteLine(0, line -> {
            String payload = payloadOf(line);
            return line.replace(b64(payload), b64(payload.replace("BATCH-00000", "BATCH-00001")));
        });
        assertThat(verifier.verify("BATCH-00000", START, WINDOW).problems())
                .singleElement().asString().contains("belongs to batch BATCH-00001");
        // The same file checked as if the window were shorter: later readings fall outside it.
        assertThat(verifier.verify("BATCH-00000", START, 5_000).problems()).isNotEmpty();
    }

    @Test
    void missingObjectAndMissingAnchorAreTheirOwnAnswers() {
        assertThat(verifier.verify("BATCH-00009", START, WINDOW).status())
                .isEqualTo(BatchVerifier.Status.OBJECT_MISSING);
        ledger.anchors.clear();
        assertThat(verifier.verify("BATCH-00000", START, WINDOW).status())
                .isEqualTo(BatchVerifier.Status.NOT_ANCHORED);
    }

    @Test
    void emptyFileMismatches() {
        store.objects.put(KEY, new byte[0]);
        BatchVerifier.Report report = verifier.verify("BATCH-00000", START, WINDOW);
        assertThat(report.status()).isEqualTo(BatchVerifier.Status.MISMATCH);
        assertThat(report.recomputedRoot()).isNull();
    }

    private List<String> lines() {
        return new ArrayList<>(new String(store.objects.get(KEY), StandardCharsets.UTF_8).lines().toList());
    }

    private void write(List<String> lines) {
        store.objects.put(KEY, (String.join("\n", lines) + "\n").getBytes(StandardCharsets.UTF_8));
    }

    private void rewriteLine(int index, UnaryOperator<String> change) {
        List<String> lines = lines();
        lines.set(index, change.apply(lines.get(index)));
        write(lines);
    }

    private static String payloadOf(String line) {
        try {
            String b64 = Readings.MAPPER.readTree(line).get("rawPayload").asText();
            return new String(Base64.getDecoder().decode(b64), StandardCharsets.UTF_8);
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String b64(String s) {
        return Base64.getEncoder().encodeToString(s.getBytes(StandardCharsets.UTF_8));
    }
}
