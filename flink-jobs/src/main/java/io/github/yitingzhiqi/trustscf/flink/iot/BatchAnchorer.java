package io.github.yitingzhiqi.trustscf.flink.iot;

import java.util.Arrays;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Stores a batch file, then anchors its root. The order matters: a root is never on chain without its
 * original in the object store. Both steps are idempotent, so the at-least-once replays of Flink are safe:
 * <ul>
 *   <li>file: written when absent; skipped when the same bytes are already there; when <i>different</i>
 *       bytes are there, nothing is overwritten and nothing is anchored ({@code OBJECT_CONFLICT}), because
 *       the stored file may be the original of a root already on chain;</li>
 *   <li>root: the ledger dedupes on (business key, hash); another hash under the same key is a
 *       {@code CONFLICT}, never a second anchor.</li>
 * </ul>
 * Conflicts only arise when a window is recomputed from different input (see ADR-0012, "late data" and
 * "restart without state"); they are logged and counted for an operator, and the job keeps running.
 */
public final class BatchAnchorer {

    private static final Logger LOG = LoggerFactory.getLogger(BatchAnchorer.class);

    private final String env;
    private final ObjectStore store;
    private final LedgerClient ledger;

    public BatchAnchorer(String env, ObjectStore store, LedgerClient ledger) {
        this.env = BatchKeys.env(env);
        this.store = store;
        this.ledger = ledger;
    }

    public BatchAnchorResult anchor(MerkleBatch batch) {
        String anchorKey = BatchKeys.businessKey(env, batch.batchId(), batch.windowStart());
        String objectKey = BatchKeys.objectKey(env, batch.batchId(), batch.windowStart());

        Optional<byte[]> existing = store.get(objectKey);
        if (existing.isEmpty()) {
            store.put(objectKey, batch.file());
        } else if (!Arrays.equals(existing.get(), batch.file())) {
            LOG.error("Batch file {} already exists with different content; not overwritten, root {} not anchored",
                    objectKey, batch.merkleRoot());
            return new BatchAnchorResult(batch, anchorKey, objectKey, BatchAnchorResult.OBJECT_CONFLICT, null, null,
                    null);
        }

        LedgerClient.AnchorOutcome outcome = ledger.anchor(anchorKey, batch.merkleRoot());
        switch (outcome.status()) {
            case CONFLICT -> LOG.error("Ledger holds another root under {}; recomputed root {} not anchored",
                    anchorKey, batch.merkleRoot());
            case REJECTED -> LOG.error("Ledger rejected anchor {} with {}", anchorKey, outcome.errorCode());
            case DEAD -> LOG.warn("Ledger gave up on anchor {} (message {}); needs an operator replay",
                    anchorKey, outcome.messageId());
            default -> LOG.info("Anchor {} root {} {}", anchorKey, batch.merkleRoot(), outcome.status());
        }
        return new BatchAnchorResult(batch, anchorKey, objectKey, outcome.status().name(), outcome.messageId(),
                outcome.txHash(), outcome.errorCode());
    }
}
