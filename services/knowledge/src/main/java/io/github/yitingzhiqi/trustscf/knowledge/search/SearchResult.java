package io.github.yitingzhiqi.trustscf.knowledge.search;

import java.util.List;

/**
 * Results best first, and how they were made.
 *
 * @param reranked whether the order comes from the reranker (otherwise from RRF)
 * @param degraded steps that were skipped and why, e.g. {@code VECTOR: MODEL_NOT_CONFIGURED}; empty when the
 *                 full pipeline ran
 * @param staleDropped fused hits left out because their version is no longer the indexed one (ADR-0016 fence)
 */
public record SearchResult(List<SearchHit> hits, boolean reranked, List<Degradation> degraded, int staleDropped) {

    public SearchResult {
        hits = List.copyOf(hits);
        degraded = List.copyOf(degraded);
    }

    public enum Stage {
        VECTOR, RERANK
    }

    /** @param reason an error code such as {@code MODEL_UNAVAILABLE} or {@code MILVUS_UNAVAILABLE} */
    public record Degradation(Stage stage, String reason) {
    }
}
