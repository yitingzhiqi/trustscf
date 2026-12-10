package io.github.yitingzhiqi.trustscf.knowledge.index;

import java.util.List;

/**
 * One retrievable piece of a document version (ADR-0016). {@code text} is exactly
 * {@code original.substring(startOffset, endOffset)}, so an answer can cite it and point back into the original
 * that is anchored on chain.
 *
 * @param seq 0-based position within the version
 * @param sectionPath the Markdown headings above the chunk, outermost first; empty before the first heading
 * @param startOffset UTF-16 index of the first character in the decoded original
 * @param endOffset UTF-16 index after the last character
 */
public record Chunk(String docId, int version, int seq, List<String> sectionPath, String text, int startOffset,
        int endOffset) {

    public Chunk {
        sectionPath = List.copyOf(sectionPath);
        if (text.isBlank()) {
            throw new IllegalArgumentException("a chunk must contain text");
        }
        if (endOffset - startOffset != text.length()) {
            throw new IllegalArgumentException("offsets do not match the text length");
        }
    }

    /** Primary key in both indexes: {@code <docId>:v<version>:<seq>}. Re-indexing writes the same keys. */
    public String chunkId() {
        return chunkId(docId, version, seq);
    }

    public static String chunkId(String docId, int version, int seq) {
        return docId + ":v" + version + ":" + seq;
    }

    /** Headings joined with " / ", for display and for the keyword index. */
    public String section() {
        return section(sectionPath);
    }

    /** How a heading path is shown and indexed: headings joined with " / ". */
    public static String section(List<String> sectionPath) {
        return String.join(" / ", sectionPath);
    }
}
