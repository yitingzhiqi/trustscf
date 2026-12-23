package io.github.yitingzhiqi.trustscf.llmgateway;

import java.time.Duration;
import java.util.List;

/** The questions asked in one context, with their vectors. Answers stay in the {@link ResponseCache}. */
interface SemanticIndex {

    boolean exists(String scope);

    /** The most similar questions, best first. */
    List<Candidate> nearest(String scope, float[] vector, int count);

    /** Adds a question; beyond {@code maxEntries} another one is dropped. The scope expires {@code ttl} from now. */
    void add(String scope, float[] vector, String answerKey, String question, int maxEntries, Duration ttl);

    void remove(String scope, String answerKey);

    /** @param similarity cosine, −1 to 1 */
    record Candidate(String answerKey, String question, double similarity) {
    }
}
