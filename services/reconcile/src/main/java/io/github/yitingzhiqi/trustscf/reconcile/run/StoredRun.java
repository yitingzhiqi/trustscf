package io.github.yitingzhiqi.trustscf.reconcile.run;

import io.github.yitingzhiqi.trustscf.reconcile.matching.Discrepancy;
import java.time.Instant;
import java.util.List;

/**
 * A stored reconciliation run with its findings.
 *
 * @param inputFingerprint SHA-256 over the sorted (type, number, hash) of every document version the
 *     run saw; equal input gives the equal fingerprint and therefore the same run
 */
public record StoredRun(long id, String batchNo, String inputFingerprint, int documentCount, Instant createdAt,
        List<Finding> findings) {

    public StoredRun {
        findings = List.copyOf(findings);
    }

    /** A discrepancy as stored, with its id (needed to ask for arbitration) and position in the list. */
    public record Finding(long id, int seq, Discrepancy discrepancy) {
    }
}
