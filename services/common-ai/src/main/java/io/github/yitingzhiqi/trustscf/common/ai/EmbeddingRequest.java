package io.github.yitingzhiqi.trustscf.common.ai;

import java.util.List;

/**
 * Texts to turn into vectors. Qwen (text-embedding-v4) unless the request names another model; only Qwen and
 * OpenAI have one here (ADR-0014, ADR-0047). There is no automatic fallback: vectors of two models must not be
 * mixed, so only the caller can decide to use another one.
 *
 * @param texts      one vector is returned per text, in the same order
 * @param dimensions vector size; {@code null} means the configured default. text-embedding-v4
 *                   accepts 2048, 1536, 1024, 768, 512, 256, 128 and 64; OpenAI's
 *                   text-embedding-3-large accepts them too, text-embedding-3-small up to 1536
 * @param model      {@code null} means the configured Qwen model
 */
public record EmbeddingRequest(List<String> texts, Integer dimensions, EmbeddingModelId model) {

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

    /** With the configured Qwen model. */
    public EmbeddingRequest(List<String> texts, Integer dimensions) {
        this(texts, dimensions, null);
    }

    public static EmbeddingRequest of(List<String> texts) {
        return new EmbeddingRequest(texts, null);
    }
}
