package io.github.yitingzhiqi.trustscf.knowledge.search;

/**
 * A chunk as Elasticsearch keeps it (ADR-0016): the text with its place in the original, plus the version's
 * title, type and content hash, which T206 needs to cite the passage and verify the document on chain.
 */
public record StoredChunk(String chunkId, String docId, int version, int seq, String docType, String contentHash,
        String title, String section, String text, int startOffset, int endOffset) {
}
