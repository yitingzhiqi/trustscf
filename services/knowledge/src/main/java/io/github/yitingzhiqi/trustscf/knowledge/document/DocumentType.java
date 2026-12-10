package io.github.yitingzhiqi.trustscf.knowledge.document;

/** What a document is; used later to filter retrieval (T205). */
public enum DocumentType {
    /** A contract between parties, e.g. a purchase or factoring agreement. */
    CONTRACT,
    /** An internal rule or procedure, e.g. a financing approval policy. */
    POLICY,
    OTHER
}
