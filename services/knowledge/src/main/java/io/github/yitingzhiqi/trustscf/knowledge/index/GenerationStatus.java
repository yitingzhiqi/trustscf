package io.github.yitingzhiqi.trustscf.knowledge.index;

/** Life of an index generation (ADR-0041); see V3__index_generations.sql. */
public enum GenerationStatus {
    /** Answers searches; exactly one. */
    ACTIVE,
    /** Kept complete but not searched: being rebuilt, or kept for a rollback. */
    STANDBY,
    /** No longer written; deleted from the stores once no indexer works on it. */
    DROPPING,
    /** Gone from the stores; the row stays as a record. */
    DROPPED;

    /** The indexer keeps both the active and the standby index complete, so either can take over. */
    public boolean writable() {
        return this == ACTIVE || this == STANDBY;
    }
}
