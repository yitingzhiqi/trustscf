package io.github.yitingzhiqi.trustscf.riskagent.tool;

/** How much harm a tool can do (ADR-0008). */
public enum AccessLevel {
    /** Reads data; calling it twice changes nothing. Offered to the model directly. */
    READ_ONLY,
    /**
     * Changes business state (approve, reject, disburse). Never offered to the model directly: from T303 the
     * agent may only propose such an action, and a person confirms it through scf-core's own API.
     */
    WRITE
}
