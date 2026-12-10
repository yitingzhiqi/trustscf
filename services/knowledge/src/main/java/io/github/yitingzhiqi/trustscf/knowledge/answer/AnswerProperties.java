package io.github.yitingzhiqi.trustscf.knowledge.answer;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Settings under {@code trustscf.knowledge.answer} (T206, ADR-0018).
 *
 * @param passages how many search hits are verified and offered to the model as evidence
 * @param minRerankScore below this best rerank score the question is refused without calling the chat model;
 *                       only applies when the search was reranked (RRF scores are not comparable across queries)
 * @param maxTokens upper bound for the answer
 * @param temperature sampling temperature; 0 keeps answers as close to the passages as the model allows
 */
@ConfigurationProperties("trustscf.knowledge.answer")
public record AnswerProperties(@DefaultValue("8") int passages, @DefaultValue("0.3") double minRerankScore,
        @DefaultValue("800") int maxTokens, @DefaultValue("0") double temperature) {

    public AnswerProperties {
        if (passages < 1 || minRerankScore < 0 || minRerankScore > 1 || maxTokens < 1 || temperature < 0
                || temperature > 1) {
            throw new IllegalArgumentException("invalid trustscf.knowledge.answer settings");
        }
    }
}
