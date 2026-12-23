package io.github.yitingzhiqi.trustscf.knowledge.search;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Settings under {@code trustscf.knowledge.search} (T205, ADR-0007).
 *
 * @param candidates how many hits each side (vector, BM25) contributes to the fusion
 * @param rrfK the RRF constant; 60 is the value from the original paper and what Elasticsearch defaults to
 * @param defaultTopK results returned when the request does not say
 * @param maxTopK most results one request may ask for
 * @param maxQueryChars longest accepted query; a question, not a document
 * @param vectorTimeout how long the search waits for embedding plus Milvus before answering from BM25 alone
 * @param backupAfter with a backup embedding model: how long the first model may take for the query vector before the
 *                    backup is asked instead (ADR-0047)
 */
@ConfigurationProperties("trustscf.knowledge.search")
public record SearchProperties(@DefaultValue("30") int candidates, @DefaultValue("60") int rrfK,
        @DefaultValue("5") int defaultTopK, @DefaultValue("20") int maxTopK,
        @DefaultValue("500") int maxQueryChars, @DefaultValue("10s") Duration vectorTimeout,
        @DefaultValue Rerank rerank, @DefaultValue("3s") Duration backupAfter) {

    public SearchProperties {
        if (candidates < 1 || rrfK < 1 || defaultTopK < 1 || maxTopK < defaultTopK || maxQueryChars < 1
                || vectorTimeout.isNegative() || vectorTimeout.isZero() || backupAfter.isNegative()
                || backupAfter.isZero()) {
            throw new IllegalArgumentException("invalid trustscf.knowledge.search settings");
        }
        if (rerank.enabled() && rerank.candidates() < maxTopK) {
            throw new IllegalArgumentException("trustscf.knowledge.search.rerank.candidates must be >= max-top-k");
        }
    }

    /**
     * Model reranking of the fused list (user decision 2026-12-10: on by default). Without a key, or when the
     * call fails, the fused order is kept and the response says so.
     *
     * @param candidates how many of the best fused chunks are sent to the reranker
     * @param documentWeight weight of the document-level score (title and opening, T209, ADR-0019) added to each
     *                       chunk's score; 0 skips the document rerank call
     */
    public record Rerank(@DefaultValue("true") boolean enabled, @DefaultValue("20") int candidates,
            @DefaultValue("0.5") double documentWeight) {

        public Rerank {
            if (documentWeight < 0 || documentWeight > 10) {
                throw new IllegalArgumentException("trustscf.knowledge.search.rerank.document-weight must be 0..10");
            }
        }
    }
}
