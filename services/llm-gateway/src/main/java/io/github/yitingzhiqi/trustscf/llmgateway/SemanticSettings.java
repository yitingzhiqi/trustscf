package io.github.yitingzhiqi.trustscf.llmgateway;

import java.time.Duration;
import java.util.Set;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Reuse of a chat answer for a question worded differently (ADR-0049).
 *
 * @param callers the only callers it applies to; none by default, which turns it off
 * @param embeddingModel finds the most similar earlier question
 * @param judgeModel decides whether both ask the same thing; similarity alone cannot tell
 * @param minSimilarity cosine below which the judge is not asked
 * @param timeout limit of each of the two extra model calls
 * @param maxEntries questions kept per context
 * @param maxQuestionLength longer questions are not compared
 * @param questionTag when the last message ends with {@code <tag>…</tag>}, only that part may be worded differently
 */
@ConfigurationProperties("trustscf.llm-gateway.cache.semantic")
record SemanticSettings(@DefaultValue Set<String> callers,
        @DefaultValue("qwen/text-embedding-v4") String embeddingModel,
        @DefaultValue("deepseek/deepseek-flash") String judgeModel,
        @DefaultValue("0.8") double minSimilarity,
        @DefaultValue("2s") Duration timeout,
        @DefaultValue("200") int maxEntries,
        @DefaultValue("300") int maxQuestionLength,
        @DefaultValue("问题") String questionTag) {

    private static final String PREFIX = "trustscf.llm-gateway.cache.semantic.";

    SemanticSettings {
        callers = callers == null ? Set.of() : Set.copyOf(callers);
        require(callers.stream().allMatch(caller -> ChatRoutes.CALLER_ID.matcher(caller).matches()),
                "callers must be valid X-Caller-Id values");
        requireModel("embedding-model", embeddingModel, Set.of(ModelTarget.QWEN, ModelTarget.OPENAI));
        requireModel("judge-model", judgeModel, Set.of(ModelTarget.QWEN, ModelTarget.DEEPSEEK));
        require(minSimilarity > 0 && minSimilarity <= 1, "min-similarity must be within (0, 1]");
        require(!timeout.isZero() && !timeout.isNegative(), "timeout must be positive");
        require(maxEntries > 0, "max-entries must be positive");
        require(maxQuestionLength > 0, "max-question-length must be positive");
        require(questionTag != null && !questionTag.isBlank(), "question-tag must not be blank");
    }

    private static void requireModel(String property, String value, Set<String> providers) {
        ModelTarget target = ModelTarget.parse(value);
        require(target != null && providers.contains(target.provider()),
                property + " must be <provider>/<model> of one of " + providers);
    }

    private static void require(boolean valid, String message) {
        if (!valid) {
            throw new IllegalArgumentException(PREFIX + message);
        }
    }
}
