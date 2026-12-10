package io.github.yitingzhiqi.trustscf.knowledge.search;

/**
 * One result. {@code text} equals {@code original.substring(startOffset, endOffset)} of that version, whose
 * SHA-256 is {@code contentHash} (anchored as {@code DOC:<docId>:v<version>}).
 *
 * @param rank 1-based position in the answer
 * @param rrfScore the fusion score
 * @param rerankScore the reranker's relevance in [0, 1], or {@code null} when the list was not reranked
 * @param vectorRank rank among the vector hits, or {@code null} when vector search did not return it
 * @param keywordRank rank among the BM25 hits, or {@code null}
 */
public record SearchHit(int rank, String chunkId, String docId, int version, int seq, String docType, String title,
        String section, String text, int startOffset, int endOffset, String contentHash, double rrfScore,
        Double rerankScore, Integer vectorRank, Integer keywordRank) {
}
