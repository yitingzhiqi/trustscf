package io.github.yitingzhiqi.trustscf.scf.access;

/**
 * Roles scf-core understands, as they arrive in {@code X-Caller-Roles} (the JWT {@code roles} claim,
 * verified and forwarded by gateway-edge, ADR-0010). Unknown names are ignored, never rejected, so
 * a token can carry roles meant for other services.
 */
public enum Role {
    /** Places orders, records receipts and confirms receivables, only as the buyer named on them. */
    BUYER,
    /** Ships orders and applies for financing, only as the supplier (creditor) named on them. */
    SUPPLIER,
    /** Approves, rejects, prepares disbursement of and settles financings. */
    FUNDER,
    /** The risk agent (P3): reads everything, changes nothing. */
    RISK_AGENT,
    /** Operations staff: list, replay and discard failed outbox messages (T615). No access to business records. */
    OPERATOR
}
