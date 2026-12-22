package io.github.yitingzhiqi.trustscf.riskagent;

import io.github.yitingzhiqi.trustscf.common.core.error.ErrorCode;

/** Error codes of risk-agent. Clients branch on {@link #code()}; never change the meaning of a released code. */
public enum RiskAgentErrorCode implements ErrorCode {

    /** The model could not be reached or answered with something unusable; nothing is made up instead. */
    MODEL_UNAVAILABLE(503, "The agent model could not be reached; retry later"),

    /** T303: only a financing in status REQUESTED can be reviewed for approval. */
    FINANCING_NOT_REVIEWABLE(409, "Only a financing waiting for approval (REQUESTED) can be reviewed"),
    /** T303: no proposal with this id. */
    PROPOSAL_NOT_FOUND(404, "Proposal not found"),
    /** T303: the financing changed after the review; the advice no longer applies. Ask for a new review. */
    PROPOSAL_STALE(409, "The financing changed after this review; request a new review"),
    /** T303: nobody decided within the proposal's lifetime. Ask for a new review. */
    PROPOSAL_EXPIRED(409, "This proposal expired; request a new review"),
    /** T303: the proposal was already decided the other way. */
    PROPOSAL_DECIDED(409, "This proposal was already decided"),
    /** T303: another decision on this proposal is in flight. */
    PROPOSAL_BUSY(409, "Another decision on this proposal is in progress"),
    /** T303: overriding the recommendation (or deciding a MANUAL_REVIEW) needs a written reason. */
    REASON_REQUIRED(400, "A reason is required when the decision differs from the recommendation"),
    /** T303: scf-core could not be reached or failed; a decision may be retried with the same choice. */
    SCF_CORE_UNAVAILABLE(503, "scf-core is temporarily unavailable; retry the same decision later"),

    IDEMPOTENCY_KEY_REUSED(409, "This idempotency key was already used for a different question"),
    RUN_IN_PROGRESS(409, "This agent run is in progress"),
    RUN_NOT_FOUND(404, "Agent run not found"),
    RUN_NOT_COMPLETED(409, "Only a completed run can be verified"),
    /** T618: no audit report with this id. */
    AUDIT_REPORT_NOT_FOUND(404, "Audit report not found"),
    LEDGER_UNAVAILABLE(503, "Ledger verification is temporarily unavailable");

    private final int httpStatus;
    private final String defaultMessage;

    RiskAgentErrorCode(int httpStatus, String defaultMessage) {
        this.httpStatus = httpStatus;
        this.defaultMessage = defaultMessage;
    }

    @Override
    public String code() {
        return "RISK_AGENT." + name();
    }

    @Override
    public int httpStatus() {
        return httpStatus;
    }

    @Override
    public String defaultMessage() {
        return defaultMessage;
    }
}
