package io.github.yitingzhiqi.trustscf.common.ai;

import java.time.Duration;
import java.util.List;

/**
 * The reranked candidates, best first.
 *
 * @param results one entry per returned candidate; {@link Ranked#index()} points into
 *                {@link RerankRequest#documents()}
 * @param provider who scored: Qwen, or the vendor llm-gateway fell back to (ADR-0047). Scores of the two are not on
 *                 the same scale
 */
public record RerankResult(List<Ranked> results, ModelProvider provider, String model, TokenUsage usage,
        Duration latency) {

    public RerankResult {
        results = List.copyOf(results);
    }

    /** @param score relevance in [0, 1]; comparable only within one call */
    public record Ranked(int index, double score) {
    }
}
