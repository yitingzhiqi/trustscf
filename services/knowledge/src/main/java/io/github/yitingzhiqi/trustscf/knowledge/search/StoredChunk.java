package io.github.yitingzhiqi.trustscf.knowledge.search;

/**
 * A chunk as Elasticsearch keeps it (ADR-0016): the text with its place in the original, plus the version's
 * title, type and content hash, which T206 needs to cite the passage and verify the document on chain.
 *
 * @param context the version's opening (ADR-0019), for reranking only; empty for chunks indexed before T208.
 *                Not covered by the anchored hash, so it never reaches an answer as evidence.
 */
public record StoredChunk(String chunkId, String docId, int version, int seq, String docType, String contentHash,
        String title, String section, String text, int startOffset, int endOffset, String context) {
}
