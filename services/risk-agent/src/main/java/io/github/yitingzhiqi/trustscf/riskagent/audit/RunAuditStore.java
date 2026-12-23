package io.github.yitingzhiqi.trustscf.riskagent.audit;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/** The run and anchor leases are fenced by their respective attempt counters. */
public interface RunAuditStore {

    void start(AuditRun run, String requestId, Instant leaseUntil);

    Optional<AuditRun> findByRequest(String requestedBy, String requestId);

    Optional<AuditRun> findOwned(String runId, String requestedBy);

    /** Any run, whoever asked for it: for the audit sweep, not for callers. */
    Optional<AuditRun> find(String runId);

    /** Run ids of every status in id order, starting after {@code after} ({@code ""} for the first page). */
    List<String> runIdsAfter(String after, int limit);

    /** Run ids that a proposal refers to but that are not stored. Runs are never deleted by this service. */
    List<String> missingProposalRuns();

    boolean reclaim(AuditRun run, Instant now, Instant leaseUntil);

    boolean complete(AuditRun run);

    boolean fail(AuditRun run, String failureKind, Instant finishedAt);

    record AnchorCandidate(String runId, String summarySha256, int attempts) {
    }

    List<AnchorCandidate> dueAnchors(Instant now, int limit);

    boolean claimAnchor(AnchorCandidate candidate, Instant now, Instant leaseUntil);

    boolean finishAnchor(AnchorCandidate candidate, AuditRun.AnchorStatus status, Instant nextAt, String error);
}
