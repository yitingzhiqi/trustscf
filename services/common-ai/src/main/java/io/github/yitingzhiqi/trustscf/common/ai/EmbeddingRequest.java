package io.github.yitingzhiqi.trustscf.common.ai;

import java.util.List;

/**
 * Texts to turn into vectors. Embeddings always come from Qwen (text-embedding-v4): Anthropic has
 * no embedding model (ADR-0014).
 *
 * @param texts      one vector is returned per text, in the same order
 * @param dimensions vector size; {@code null} means the configured default. text-embedding-v4
 *                   accepts 2048, 1536, 1024, 768, 512, 256, 128 and 64
 */
public record EmbeddingRequest(List<String> texts, Integer dimensions) {

    static final List<Integer> SUPPORTED_DIMENSIONS = List.of(2048, 1536, 1024, 768, 512, 256, 128, 64);

    public EmbeddingRequest {
        if (texts == null || texts.isEmpty()) {
            throw new IllegalArgumentException("texts must not be empty");
        }
        texts = List.copyOf(texts);
        for (int i = 0; i < texts.size(); i++) {
            if (texts.get(i).isBlank()) {
                throw new IllegalArgumentException("text " + i + " is blank");
            }
        }
        if (dimensions != null && !SUPPORTED_DIMENSIONS.contains(dimensions)) {
            throw new IllegalArgumentException("unsupported dimensions " + dimensions
                    + ", expected one of " + SUPPORTED_DIMENSIONS);
        }
    }

    public static EmbeddingRequest of(List<String> texts) {
        return new EmbeddingRequest(texts, null);
    }
}
