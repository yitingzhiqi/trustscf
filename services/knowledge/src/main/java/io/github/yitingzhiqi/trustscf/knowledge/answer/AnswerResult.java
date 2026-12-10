package io.github.yitingzhiqi.trustscf.knowledge.answer;

import io.github.yitingzhiqi.trustscf.knowledge.search.SearchResult.Degradation;
import java.util.List;

/**
 * An answer with the passages it rests on, or a refusal.
 *
 * @param answered false when the question was refused; then {@code answer} is a fixed refusal sentence and
 *                 {@code citations} is empty
 * @param answer the answer, citing passages as {@code [n]} where n is a {@link Citation#number()}
 * @param refusalReason why the question was refused, null when answered
 * @param citations the passages the answer actually cites, numbered 1..n in order of first citation
 * @param warnings documents left out because they failed verification, and other things the reader should know
 * @param reranked whether the evidence order came from the reranker
 * @param degraded search steps that were skipped (T205)
 */
public record AnswerResult(boolean answered, String answer, RefusalReason refusalReason, List<Citation> citations,
        List<Warning> warnings, boolean reranked, List<Degradation> degraded) {

    public AnswerResult {
        citations = List.copyOf(citations);
        warnings = List.copyOf(warnings);
        degraded = List.copyOf(degraded);
    }

    public enum RefusalReason {
        /** Search found nothing, or nothing relevant enough; the model was not called. */
        NO_EVIDENCE,
        /** Every passage found belongs to a document that failed verification; the model was not called. */
        EVIDENCE_REJECTED,
        /** The model said the passages do not answer the question. */
        MODEL_DECLINED,
        /** The model answered without citing any passage, so the answer cannot be trusted. */
        NO_CITATION
    }

    /** How far a cited passage was checked. */
    public enum Verification {
        /** The original hashes to what is on chain and the passage is exactly that original's text. */
        VERIFIED,
        /** The passage matches the stored original, but nothing is on chain yet (anchoring is asynchronous). */
        NOT_ANCHORED
    }

    /**
     * @param number the {@code [n]} used in the answer
     * @param text exactly {@code original.substring(startOffset, endOffset)} of that version
     * @param contentHash SHA-256 of the original, anchored as {@code DOC:<docId>:v<version>}
     */
    public record Citation(int number, String chunkId, String docId, int version, String title, String section,
            String text, int startOffset, int endOffset, String contentHash, Verification verification) {
    }

    public enum WarningType {
        /** The stored original no longer hashes to what was anchored: it was changed after import. */
        DOCUMENT_TAMPERED,
        /** The original is gone from the object store. */
        ORIGINAL_MISSING,
        /** The indexed passage is not the original's text at its offsets, or was cut from another content. */
        PASSAGE_MISMATCH,
        /** The version is not in the database (it can only have been removed behind the service's back). */
        VERSION_UNKNOWN,
        /** A cited document is not on chain yet; its passages were used but are marked NOT_ANCHORED. */
        DOCUMENT_NOT_ANCHORED,
        /** The model cited a passage number it was not given; the marker was removed. */
        UNKNOWN_CITATION,
        /** The answer hit the token limit and may be incomplete. */
        ANSWER_TRUNCATED
    }

    /** @param docId null for warnings that are not about one document */
    public record Warning(WarningType type, String docId, Integer version, String message) {
    }
}
