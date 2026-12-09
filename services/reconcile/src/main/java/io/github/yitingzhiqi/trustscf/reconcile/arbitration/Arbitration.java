package io.github.yitingzhiqi.trustscf.reconcile.arbitration;

import io.github.yitingzhiqi.trustscf.ledger.api.VerifyResult;
import io.github.yitingzhiqi.trustscf.reconcile.document.StoredDocument;
import java.util.List;

/**
 * Result of checking disputed documents against the chain.
 *
 * @param verdict the conclusion over all documents
 * @param documents one line per document, in the order they were asked about
 */
public record Arbitration(Verdict verdict, List<Checked> documents) {

    public Arbitration {
        documents = List.copyOf(documents);
    }

    public enum Verdict {
        /** At least one document differs from what its source anchored: those records were changed. */
        TAMPERED,
        /** Every document matches its anchor: the discrepancy is a genuine business difference. */
        AUTHENTIC,
        /** Nothing differs from the chain, but at least one document was never anchored: cannot decide. */
        UNDECIDABLE
    }

    /**
     * @param businessKey key the hash is looked up under, {@code recon:<batch>:<type>:<docNo>}
     * @param recomputedHash canonical hash recomputed from the stored fields (ADR-0013)
     * @param status MATCH: same as anchored; MISMATCH: changed after anchoring; NOT_ANCHORED: no anchor
     * @param onChainHash what the chain holds, null when nothing is anchored
     */
    public record Checked(StoredDocument document, String businessKey, String recomputedHash,
            VerifyResult.Status status, String onChainHash) {
    }
}
