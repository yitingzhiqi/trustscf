package io.github.yitingzhiqi.trustscf.knowledge.index;

/**
 * Version of the code that decides what an index contains: {@link MarkdownChunker}, {@link DocumentLead},
 * {@link IndexDispatcher#embeddingInput}, the Elasticsearch mapping and the Milvus schema (T617, ADR-0041).
 *
 * <p>Raise {@link #VERSION} whenever a change there alters what is written for the same original.
 * {@code IndexRulesTest} fails until it is raised. The running index then counts as outdated, and
 * {@code make index-rebuild} builds a new one. Settings (chunk size, dimensions) need no new version: they are
 * compared by value.
 */
public final class IndexRules {

    public static final int VERSION = 1;

    /** Rules version of an index built before generations were recorded: nobody knows which rules made it. */
    static final int UNKNOWN = 0;

    private IndexRules() {
    }
}
