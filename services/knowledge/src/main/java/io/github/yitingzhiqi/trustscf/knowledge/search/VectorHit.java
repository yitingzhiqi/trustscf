package io.github.yitingzhiqi.trustscf.knowledge.search;

/** A vector-search hit: which chunk, of which version, and its cosine similarity to the query. */
public record VectorHit(String chunkId, String docId, int version, double score) {
}
