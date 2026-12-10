package io.github.yitingzhiqi.trustscf.knowledge.document;

/** Where a version's anchor is (ADR-0015). Whether it is on chain yet is answered by verification. */
public enum AnchorStatus {
    /** Stored, not yet accepted by the ledger; the dispatcher keeps trying. */
    PENDING,
    /** The ledger accepted it; the ledger's own local message table delivers it to the chain. */
    SUBMITTED,
    /** The ledger refused it for good, e.g. its key already holds another hash. Needs a person. */
    REJECTED
}
