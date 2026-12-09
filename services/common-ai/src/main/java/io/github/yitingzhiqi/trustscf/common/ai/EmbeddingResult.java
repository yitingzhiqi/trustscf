package io.github.yitingzhiqi.trustscf.common.ai;

import java.time.Duration;
import java.util.List;

/**
 * Vectors for an {@link EmbeddingRequest}, in request order. The arrays are the caller's to keep;
 * record equality on them is by reference, so compare vectors with {@link java.util.Arrays}.
 */
public record EmbeddingResult(List<float[]> vectors, ModelProvider provider, String model, int dimensions,
        TokenUsage usage, Duration latency) {

    public EmbeddingResult {
        vectors = List.copyOf(vectors);
    }
}
