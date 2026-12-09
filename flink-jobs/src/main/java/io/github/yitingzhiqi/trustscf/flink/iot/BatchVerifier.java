package io.github.yitingzhiqi.trustscf.flink.iot;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Checks one batch window end to end: fetch the original file from the object store, recompute the Merkle
 * root exactly as the job does ({@link BatchAssembler}), and compare it with the root on chain. Any changed,
 * added or removed reading changes the root, so the answer is {@code MISMATCH}. Reordering lines does not:
 * the leaf order comes from the readings, not from the file.
 */
public final class BatchVerifier {

    public enum Status {
        /** Recomputed root equals the root on chain: the stored readings are the anchored ones. */
        MATCH,
        /** The file no longer yields the anchored root, or contains lines the job never writes. */
        MISMATCH,
        /** Nothing is anchored under this batch window. */
        NOT_ANCHORED,
        /** No batch file under the derived object key. */
        OBJECT_MISSING
    }

    /**
     * @param recomputedRoot root over the valid readings in the file; null when there are none
     * @param problems       human-readable reasons, one per bad line, empty for a clean file
     */
    public record Report(Status status, String anchorKey, String objectKey, String recomputedRoot,
            String onChainRoot, int readings, List<String> problems) {
    }

    private final String env;
    private final ObjectStore store;
    private final LedgerClient ledger;

    public BatchVerifier(String env, ObjectStore store, LedgerClient ledger) {
        this.env = BatchKeys.env(env);
        this.store = store;
        this.ledger = ledger;
    }

    /**
     * @param windowStart start of the window, epoch ms
     * @param window      window length the job ran with, to reject readings from another window
     */
    public Report verify(String batchId, long windowStart, long window) {
        String anchorKey = BatchKeys.businessKey(env, batchId, windowStart);
        String objectKey = BatchKeys.objectKey(env, batchId, windowStart);
        Optional<byte[]> file = store.get(objectKey);
        if (file.isEmpty()) {
            return new Report(Status.OBJECT_MISSING, anchorKey, objectKey, null, null, 0, List.of());
        }

        List<String> problems = new ArrayList<>();
        List<TelemetryRecord> readings = new ArrayList<>();
        for (BatchFileCodec.Line line : BatchFileCodec.decode(file.get())) {
            if (line.record().isEmpty()) {
                problems.add("line " + line.number() + ": not a valid signed reading");
                continue;
            }
            TelemetryRecord r = line.record().get();
            if (!r.batchId().equals(batchId)) {
                problems.add("line " + line.number() + ": " + r.eventId() + " belongs to batch " + r.batchId());
            } else if (r.eventTime() < windowStart || r.eventTime() >= windowStart + window) {
                problems.add("line " + line.number() + ": " + r.eventId() + " is outside the window");
            }
            readings.add(r);
        }
        if (readings.size() != readings.stream().map(TelemetryRecord::eventId).distinct().count()) {
            problems.add("duplicate event ids: the job writes each reading once");
        }

        String recomputed = readings.isEmpty() ? null
                : BatchAssembler.assemble(batchId, windowStart, windowStart + window, readings).merkleRoot();
        // An empty or unreadable file cannot match anything; ask the chain with a placeholder hash.
        LedgerClient.VerifyOutcome onChain = ledger.verify(anchorKey, recomputed != null ? recomputed : "ff".repeat(32));
        Status status = switch (onChain.status()) {
            case NOT_ANCHORED -> Status.NOT_ANCHORED;
            case MATCH -> problems.isEmpty() ? Status.MATCH : Status.MISMATCH;
            case MISMATCH -> Status.MISMATCH;
        };
        return new Report(status, anchorKey, objectKey, recomputed, onChain.onChainHash(), readings.size(),
                List.copyOf(problems));
    }
}
