package io.github.yitingzhiqi.trustscf.knowledge.answer;

import java.util.function.Consumer;

/**
 * Turns the model's raw text, as it arrives, into the text the reader will get in the end (T622, ADR-0046).
 *
 * <p>Nothing goes out before the first valid citation: an answer without one is refused, and the reader should not
 * have seen it by then. Text that may still change (an open marker, the start of {@code NO_ANSWER}, trailing blanks)
 * waits for the next piece.
 */
final class AnswerDraft {

    private final Consumer<String> reader;
    private final StringBuilder raw = new StringBuilder();
    private final int passages;
    private int handedOver;

    AnswerDraft(Consumer<String> reader, int passages) {
        this.reader = reader;
        this.passages = passages;
    }

    void add(String piece) {
        raw.append(piece);
        if (!AnswerPrompt.declined(raw.toString())) {
            handOver(AnswerPrompt.settled(raw.toString()));
        }
    }

    /** The whole text was accepted: hand over what was still waiting. */
    void finish() {
        handOver(raw.toString());
    }

    private void handOver(String text) {
        AnswerPrompt.Parsed parsed = AnswerPrompt.parse(text, passages);
        if (!parsed.cited().isEmpty() && parsed.text().length() > handedOver) {
            String more = parsed.text().substring(handedOver);
            handedOver = parsed.text().length();
            reader.accept(more);
        }
    }
}
