package io.github.yitingzhiqi.trustscf.flink.iot;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class BatchAnchorerTest {

    private final InMemoryObjectStore store = new InMemoryObjectStore();
    private final InMemoryLedger ledger = new InMemoryLedger();
    private final BatchAnchorer anchorer = new BatchAnchorer("dev", store, ledger);
    private final MerkleBatch batch = BatchAssembler.assemble("BATCH-00000", BatchAssemblerTest.START,
            BatchAssemblerTest.END, BatchAssemblerTest.sample());

    @Test
    void storesTheFileThenAnchorsTheRoot() {
        BatchAnchorResult result = anchorer.anchor(batch);

        assertThat(result.anchorStatus()).isEqualTo("SUCCEEDED");
        assertThat(result.objectKey()).isEqualTo("iot-batches/dev/BATCH-00000/20261209T0800Z.ndjson");
        assertThat(store.objects.get(result.objectKey())).isEqualTo(batch.file());
        assertThat(ledger.anchors).containsEntry("IOT:dev:BATCH-00000:20261209T0800Z", batch.merkleRoot());
    }

    @Test
    void replayIsIdempotent() {
        anchorer.anchor(batch);
        BatchAnchorResult again = anchorer.anchor(BatchAssembler.assemble("BATCH-00000", BatchAssemblerTest.START,
                BatchAssemblerTest.END, BatchAssemblerTest.sample()));

        assertThat(again.anchorStatus()).isEqualTo("SUCCEEDED");
        assertThat(store.puts.get()).isEqualTo(1);
        assertThat(ledger.anchors).hasSize(1);
    }

    @Test
    void neverOverwritesADifferentFileAndAnchorsNothing() {
        anchorer.anchor(batch);
        List<TelemetryRecord> more = new ArrayList<>(BatchAssemblerTest.sample());
        more.add(Readings.record("DEV-000009", "BATCH-00000", 1,
                Instant.ofEpochMilli(BatchAssemblerTest.START + 1), 4.0));
        MerkleBatch recomputed = BatchAssembler.assemble("BATCH-00000", BatchAssemblerTest.START,
                BatchAssemblerTest.END, more);

        BatchAnchorResult result = anchorer.anchor(recomputed);

        assertThat(result.anchorStatus()).isEqualTo(BatchAnchorResult.OBJECT_CONFLICT);
        assertThat(store.objects.get(result.objectKey())).isEqualTo(batch.file());
        assertThat(ledger.calls.get()).isEqualTo(1);
    }

    @Test
    void reportsALedgerConflictWithoutFailing() {
        ledger.anchors.put("IOT:dev:BATCH-00000:20261209T0800Z", "ab".repeat(32));
        BatchAnchorResult result = anchorer.anchor(batch);
        assertThat(result.anchorStatus()).isEqualTo("CONFLICT");
        assertThat(result.errorCode()).isEqualTo("LEDGER.HASH_CONFLICT");
    }

    @Test
    void retriesAfterTheLedgerWasDownStoreTheFileOnce() {
        var down = new LedgerClient() {
            int calls;

            @Override
            public AnchorOutcome anchor(String key, String hash) {
                if (calls++ == 0) {
                    throw new LedgerUnavailableException("down", null);
                }
                return ledger.anchor(key, hash);
            }

            @Override
            public VerifyOutcome verify(String key, String hash) {
                return ledger.verify(key, hash);
            }

            @Override
            public void close() {
            }
        };
        BatchAnchorer flaky = new BatchAnchorer("dev", store, down);
        assertThatThrownBy(() -> flaky.anchor(batch)).isInstanceOf(LedgerClient.LedgerUnavailableException.class);
        // Flink restarts from the checkpoint and the window fires again with the same content.
        assertThat(flaky.anchor(batch).anchorStatus()).isEqualTo("SUCCEEDED");
        assertThat(store.puts.get()).isEqualTo(1);
        assertThat(store.get(BatchKeys.objectKey("dev", "BATCH-00000", BatchAssemblerTest.START)))
                .map(b -> b.length).isEqualTo(Optional.of(batch.file().length));
    }
}
