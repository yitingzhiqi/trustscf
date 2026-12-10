package io.github.yitingzhiqi.trustscf.common.ai;

import java.util.List;

/**
 * Orders candidate texts by how well each answers {@code query} (a cross-encoder reranker, Qwen
 * {@code qwen3-rerank}). Scores are only comparable within one call.
 *
 * @param documents the candidates, at most {@value #MAX_DOCUMENTS}; results refer to them by index
 * @param topN      how many of the best to return; {@code null} means all
 */
public record RerankRequest(String query, List<String> documents, Integer topN) {

    /** Far below the provider's limit (500): reranking is meant for a short candidate list. */
    public static final int MAX_DOCUMENTS = 100;

    public RerankRequest {
        if (query == null || query.isBlank()) {
            throw new IllegalArgumentException("query must not be blank");
        }
        if (documents == null || documents.isEmpty()) {
            throw new IllegalArgumentException("documents must not be empty");
        }
        if (documents.size() > MAX_DOCUMENTS) {
            throw new IllegalArgumentException("at most " + MAX_DOCUMENTS + " documents, got " + documents.size());
        }
        documents = List.copyOf(documents);
        for (int i = 0; i < documents.size(); i++) {
            if (documents.get(i).isBlank()) {
                throw new IllegalArgumentException("document " + i + " is blank");
            }
        }
        if (topN != null && topN < 1) {
            throw new IllegalArgumentException("topN must be positive");
        }
    }

    public static RerankRequest of(String query, List<String> documents) {
        return new RerankRequest(query, documents, null);
    }
}
