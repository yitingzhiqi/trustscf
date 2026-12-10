package io.github.yitingzhiqi.trustscf.knowledge.search;

/** A BM25 hit with its full chunk (Elasticsearch returns the source with the hit). */
public record KeywordHit(StoredChunk chunk, double score) {
}
