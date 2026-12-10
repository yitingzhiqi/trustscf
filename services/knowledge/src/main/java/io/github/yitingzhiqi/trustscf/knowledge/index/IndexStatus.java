package io.github.yitingzhiqi.trustscf.knowledge.index;

/** Index state of a document version (ADR-0016); see V2__add_index_state.sql. */
public enum IndexStatus {
    /** Not indexed yet, or waiting for a retry. */
    PENDING,
    /** Every chunk is in Milvus and Elasticsearch. */
    INDEXED,
    /** A newer version is indexed; this version's chunks were removed or never written. */
    SUPERSEDED,
    /** The original in S3 is missing or does not match the recorded hash; it is never indexed. */
    FAILED
}
