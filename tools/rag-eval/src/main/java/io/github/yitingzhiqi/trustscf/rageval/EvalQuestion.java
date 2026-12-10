package io.github.yitingzhiqi.trustscf.rageval;

import java.util.List;

/**
 * One evaluation question with its expected outcome.
 *
 * @param id stable id, e.g. {@code fact:contract-purchase-0001:unit_price}
 * @param expectedAnswer the reference answer shown to the judge; for UNANSWERABLE a note that refusing is right
 * @param matchers strings that must all appear in the normalised answer for the rule check; empty when only the
 *                 judge can tell (or for UNANSWERABLE)
 * @param expectedDocs the latest version of every document the answer rests on; empty for UNANSWERABLE
 */
public record EvalQuestion(String id, Category category, String question, String expectedAnswer,
        List<String> matchers, List<DocRef> expectedDocs) {

    public EvalQuestion {
        matchers = List.copyOf(matchers);
        expectedDocs = List.copyOf(expectedDocs);
    }

    public enum Category {
        /** One fact from the latest version of one document, asked without the document title. */
        FACT,
        /** A fact a revision changed, or the value before the revision; the answer must use the latest version. */
        REVISION,
        /** Compares the same fact across all documents of one kind. */
        CROSS,
        /** The documents do not answer it; the right outcome is a refusal. */
        UNANSWERABLE
    }

    public record DocRef(String docId, int version) {
    }

    public boolean answerable() {
        return category != Category.UNANSWERABLE;
    }
}
