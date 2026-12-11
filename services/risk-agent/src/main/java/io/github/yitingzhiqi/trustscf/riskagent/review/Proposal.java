package io.github.yitingzhiqi.trustscf.riskagent.review;

import io.github.yitingzhiqi.trustscf.riskagent.review.RiskAdvice.Recommendation;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.temporal.ChronoUnit;

/**
 * One row of {@code ra_proposal}: the agent's advice on a financing and, once a person acted, their decision.
 *
 * @param snapshot the financing as the agent saw it; a decision is refused once it no longer matches
 */
public record Proposal(long id, String requestedBy, String requestId, String runId, long receivableId, long financingId,
        Snapshot snapshot, Recommendation recommendation, String adviceJson, Status status, Instant expiresAt,
        Decision decision, String decidedBy, String decisionReason, String scfStatus, Instant createdAt,
        Instant decidedAt) {

    /** What scf-core said about the financing when the review started. */
    public record Snapshot(String status, BigDecimal amount, Instant updatedAt) {

        boolean matches(String status, BigDecimal amount, Instant updatedAt) {
            return this.status.equals(status) && this.amount.compareTo(amount) == 0 && updatedAt != null
                    && this.updatedAt.truncatedTo(ChronoUnit.MICROS).equals(updatedAt.truncatedTo(ChronoUnit.MICROS));
        }
    }

    public enum Status {
        /** Waiting for a funder. */
        PENDING,
        /** A funder decided; the call to scf-core has not been acknowledged yet. Only the same decision may retry. */
        DECIDING,
        /** scf-core carried out the funder's decision. */
        CONFIRMED,
        /** The financing changed after the review (or scf-core refused the decision as conflicting). */
        STALE,
        /** Nobody decided within {@code proposal-ttl}. */
        EXPIRED
    }

    /** What a person may do with a proposal: the two scf-core decisions, never disbursement. */
    public enum Decision {
        APPROVE, REJECT
    }

    /** A decision that differs from the recommendation, or any decision on MANUAL_REVIEW, is an override. */
    boolean overrides(Decision decision) {
        return switch (recommendation) {
            case APPROVE -> decision != Decision.APPROVE;
            case REJECT -> decision != Decision.REJECT;
            case MANUAL_REVIEW -> true;
        };
    }

    /** The {@code Idempotency-Key} of the scf-core decision: one proposal can only ever be decided once. */
    String scfRequestId() {
        return "risk-proposal-" + id;
    }
}
