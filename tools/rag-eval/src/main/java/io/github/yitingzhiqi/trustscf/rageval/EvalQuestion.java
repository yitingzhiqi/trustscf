package io.github.yitingzhiqi.trustscf.rageval;

import java.util.List;

/**
 * One evaluation question with its expected outcome.
 *
 * @param id stable id, e.g. {@code fact:contract-purchase-0001:unit_price}
 * @param expectedAnswer the reference answer shown to the judge; for UNANSWERABLE a note that refusing is right
 * @param matchers strings that must all appear in the normalised answer for the rule check; empty when only the
 *                 judge can tell (or for UNANSWERABLE)
 * @param expectedDocs the latest version of every document the answer rests on; empty for questions without an answer
 * @param evidence hard questions only (T610): every statement the answer needs; retrieval succeeds only when all of
 *                 them are found, however good the best single hit is
 */
public record EvalQuestion(String id, Category category, String question, String expectedAnswer,
        List<String> matchers, List<DocRef> expectedDocs, List<Evidence> evidence) {

    public EvalQuestion {
        matchers = List.copyOf(matchers);
        expectedDocs = List.copyOf(expectedDocs);
        evidence = List.copyOf(evidence);
    }

    /** A question of the template set, which has no evidence list. */
    public EvalQuestion(String id, Category category, String question, String expectedAnswer, List<String> matchers,
            List<DocRef> expectedDocs) {
        this(id, category, question, expectedAnswer, matchers, expectedDocs, List.of());
    }

    public enum Category {
        /** One fact from the latest version of one document, asked without the document title. */
        FACT,
        /** A fact a revision changed, or the value before the revision; the answer must use the latest version. */
        REVISION,
        /** Compares the same fact across all documents of one kind. */
        CROSS,
        /** The documents do not answer it; the right outcome is a refusal. */
        UNANSWERABLE,
        /** Hard set: one fact, asked in everyday words that avoid the wording of the document. */
        COLLOQUIAL,
        /** Hard set: needs two or more statements combined, sometimes with arithmetic or a rule from a policy. */
        MULTI_HOP,
        /** Hard set: compares two documents and names the winner. */
        COMPARE,
        /** Hard set: names a real document and a plausible term it does not contain; the right outcome is a refusal. */
        NEAR_MISS;

        /** The hand-written questions of {@code hard-questions.json}, reported apart from the template set. */
        public boolean hard() {
            return ordinal() >= COLLOQUIAL.ordinal();
        }

        public boolean answerable() {
            return this != UNANSWERABLE && this != NEAR_MISS;
        }
    }

    public record DocRef(String docId, int version) {
    }

    /** A statement of one document version, quoted as the document writes it. */
    public record Evidence(DocRef doc, String text) {
    }

    public boolean answerable() {
        return category.answerable();
    }
}
