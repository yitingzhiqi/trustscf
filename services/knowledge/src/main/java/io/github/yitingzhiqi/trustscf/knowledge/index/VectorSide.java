package io.github.yitingzhiqi.trustscf.knowledge.index;

/** Which of a generation's vector collections: one per embedding model, never mixed (ADR-0047). */
public enum VectorSide {
    /** The model searches use. */
    PRIMARY,
    /** The model of a second vendor, used while the first one fails. */
    BACKUP
}
