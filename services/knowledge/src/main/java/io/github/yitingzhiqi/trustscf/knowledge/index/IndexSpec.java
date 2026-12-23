package io.github.yitingzhiqi.trustscf.knowledge.index;

import io.github.yitingzhiqi.trustscf.common.ai.EmbeddingModelId;

/**
 * Everything that decides what an index contains (ADR-0041). Two indexes with equal specs hold the same chunks and
 * vectors for the same originals, so an index is outdated exactly when its spec differs from the configured one.
 *
 * @param rulesVersion {@link IndexRules#VERSION} of the code that built it
 * @param vectorModel embedding model, {@code <provider>/<model>}; queries are embedded with the same one (ADR-0047)
 * @param backupVectorModel model of the second vector collection, or null when there is none
 */
public record IndexSpec(int rulesVersion, int dimensions, int maxChars, int overlapChars, int leadChars,
        String vectorModel, String backupVectorModel) {

    /**
     * What the running code and configuration would build now.
     *
     * @throws IllegalArgumentException when a model name is malformed or both are the same
     */
    static IndexSpec configured(IndexProperties properties) {
        IndexProperties.Chunking c = properties.chunking();
        IndexProperties.Embedding e = properties.embedding();
        String model = EmbeddingModelId.parse(e.model()).toString();
        String backup = e.backupModel() == null || e.backupModel().isBlank() ? null
                : EmbeddingModelId.parse(e.backupModel().strip()).toString();
        if (model.equals(backup)) {
            throw new IllegalArgumentException("the backup embedding model must differ from " + model);
        }
        return new IndexSpec(IndexRules.VERSION, e.dimensions(), c.maxChars(), c.overlapChars(), c.leadChars(), model,
                backup);
    }

    IndexSpec withRulesVersion(int version) {
        return new IndexSpec(version, dimensions, maxChars, overlapChars, leadChars, vectorModel, backupVectorModel);
    }

    public MarkdownChunker chunker() {
        return new MarkdownChunker(maxChars, overlapChars, leadChars);
    }
}
