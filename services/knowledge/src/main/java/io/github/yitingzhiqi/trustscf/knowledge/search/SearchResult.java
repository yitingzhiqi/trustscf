package io.github.yitingzhiqi.trustscf.knowledge.search;

import java.util.List;

/**
 * Results best first, and how they were made.
 *
 * @param reranked whether the order comes from the reranker (otherwise from RRF)
 * @param degraded steps that were skipped or done by a stand-in, and why, e.g. {@code VECTOR: MODEL_NOT_CONFIGURED};
 *                 empty when the full pipeline ran
 * @param staleDropped fused hits left out because their version is no longer the indexed one (ADR-0016 fence)
 * @param debug every route's candidates, only when the request asked for it; otherwise {@code null}
 */
public record SearchResult(List<SearchHit> hits, boolean reranked, List<Degradation> degraded, int staleDropped,
        Debug debug) {

    public SearchResult(List<SearchHit> hits, boolean reranked, List<Degradation> degraded, int staleDropped) {
        this(hits, reranked, degraded, staleDropped, null);
    }

    public SearchResult {
        hits = List.copyOf(hits);
        degraded = List.copyOf(degraded);
    }

    /** Whether a threshold tuned for the rerank model's scores means anything for these (ADR-0047). */
    public boolean calibratedScores() {
        return reranked && degraded.stream().noneMatch(d -> d.stage() == Stage.RERANK_PRIMARY);
    }

    public enum Stage {
        /** No vector search at all: keyword results only. */
        VECTOR,
        /** The first embedding model failed, the backup collection answered instead (ADR-0047). */
        VECTOR_PRIMARY,
        RERANK,
        DOCUMENT_RERANK,
        /** Chunks scored by the chat model llm-gateway falls back to, not by the rerank model (ADR-0047). */
        RERANK_PRIMARY
    }

    /**
     * What each step of the search saw (T209), for evaluation and debugging. Holds chunk ids and scores, never
     * the query.
     *
     * @param vector the vector route's candidates, best first (cosine similarity)
     * @param keyword the BM25 route's candidates, best first (BM25 score)
     * @param fused the RRF fusion of both, best first; {@code stale} marks hits dropped by the version fence
     * @param reranked the rerank window, in final order; empty when not reranked
     */
    public record Debug(List<RouteHit> vector, List<RouteHit> keyword, List<FusedHit> fused,
            List<Reranked> reranked) {

        public Debug {
            vector = List.copyOf(vector);
            keyword = List.copyOf(keyword);
            fused = List.copyOf(fused);
            reranked = List.copyOf(reranked);
        }
    }

    /** @param rank 1-based within its route */
    public record RouteHit(int rank, String chunkId, double score) {
    }

    public record FusedHit(String chunkId, double rrfScore, Integer vectorRank, Integer keywordRank, boolean stale) {
    }

    /** @param documentScore {@code null} without a document rerank; {@code combined} is what the order is by */
    public record Reranked(String chunkId, double chunkScore, Double documentScore, double combined) {
    }

    /** @param reason an error code such as {@code MODEL_UNAVAILABLE} or {@code MILVUS_UNAVAILABLE} */
    public record Degradation(Stage stage, String reason) {
    }
}
