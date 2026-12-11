package io.github.yitingzhiqi.trustscf.riskagent.tool;

/** How much harm a tool can do (ADR-0008). */
public enum AccessLevel {
    /** Reads data; calling it twice changes nothing. Offered to the model directly. */
    READ_ONLY,
    /**
     * Changes business state (approve, reject, disburse). Never offered to the model: the agent only proposes
     * such an action, and a funder confirms it ({@code review.FinancingReviewService}, T303).
     */
    WRITE
}
