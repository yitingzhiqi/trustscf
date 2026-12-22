package io.github.yitingzhiqi.trustscf.knowledge.index;

/**
 * Everything that decides what an index contains (ADR-0041). Two indexes with equal specs hold the same chunks and
 * vectors for the same originals, so an index is outdated exactly when its spec differs from the configured one.
 *
 * @param rulesVersion {@link IndexRules#VERSION} of the code that built it
 */
public record IndexSpec(int rulesVersion, int dimensions, int maxChars, int overlapChars, int leadChars) {

    /** What the running code and configuration would build now. */
    static IndexSpec configured(IndexProperties properties) {
        IndexProperties.Chunking c = properties.chunking();
        return new IndexSpec(IndexRules.VERSION, properties.embedding().dimensions(), c.maxChars(), c.overlapChars(),
                c.leadChars());
    }

    IndexSpec withRulesVersion(int version) {
        return new IndexSpec(version, dimensions, maxChars, overlapChars, leadChars);
    }

    public MarkdownChunker chunker() {
        return new MarkdownChunker(maxChars, overlapChars, leadChars);
    }
}
