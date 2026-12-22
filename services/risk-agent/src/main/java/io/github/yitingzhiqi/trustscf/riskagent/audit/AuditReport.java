package io.github.yitingzhiqi.trustscf.riskagent.audit;

import java.time.Instant;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/**
 * The result of one sweep over the stored runs.
 *
 * @param id       {@code null} until stored
 * @param runs     the runs looked at, by outcome
 * @param problems how many runs have each problem; every problem has an entry
 * @param findings details, at most {@link AuditSweep#MAX_FINDINGS_PER_PROBLEM} per problem
 */
public record AuditReport(Long id, Status status, Instant startedAt, Instant finishedAt, Tally runs,
        Map<Problem, Integer> problems, List<Finding> findings) {

    /** {@code INCOMPLETE}: the ledger could not answer for at least one run, so no findings does not mean no problems. */
    public enum Status { COMPLETE, INCOMPLETE }

    public enum Problem {
        /** The record no longer matches its own digest or the one on chain. */
        TAMPERED,
        /** The row holds values this service never writes. */
        UNREADABLE,
        /** A proposal refers to a run that is gone. */
        MISSING,
        /** Completed long ago, but the chain has no digest for it: it cannot be vouched for. */
        UNANCHORED
    }

    /**
     * @param total       runs looked at
     * @param intact      match the chain
     * @param notFinished still running or failed: there is nothing to anchor
     * @param pending     completed recently and not on chain yet
     * @param unchecked   the ledger did not answer; includes runs that were found to be a problem without it
     */
    public record Tally(int total, int intact, int notFinished, int pending, int unchecked) {
    }

    /** @param ledgerStatus {@code null} when the ledger was not asked */
    public record Finding(String runId, Problem problem, String storedSha256, String recomputedSha256,
            String ledgerStatus) {
    }

    public AuditReport {
        var counts = new EnumMap<Problem, Integer>(Problem.class);
        for (Problem problem : Problem.values()) {
            counts.put(problem, problems.getOrDefault(problem, 0));
        }
        problems = counts;
        findings = List.copyOf(findings);
    }

    int problemCount() {
        return problems.values().stream().mapToInt(Integer::intValue).sum();
    }
}
