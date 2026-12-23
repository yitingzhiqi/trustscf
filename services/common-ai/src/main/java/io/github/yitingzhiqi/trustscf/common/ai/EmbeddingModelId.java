package io.github.yitingzhiqi.trustscf.common.ai;

import java.util.Locale;

/**
 * Names one embedding model, written {@code <provider>/<model>} like in llm-gateway, e.g.
 * {@code qwen/text-embedding-v4}. Vectors of different models are not comparable, not even with the same
 * dimensions, so whoever stores vectors must store this with them and embed queries with the same model (ADR-0047).
 */
public record EmbeddingModelId(ModelProvider provider, String model) {

    public EmbeddingModelId {
        if (provider == null || model == null || !model.matches("[A-Za-z0-9._:-]{1,80}")) {
            throw new IllegalArgumentException("an embedding model is written <provider>/<model>");
        }
    }

    public static EmbeddingModelId parse(String value) {
        int slash = value == null ? -1 : value.indexOf('/');
        if (slash > 0) {
            for (ModelProvider provider : ModelProvider.values()) {
                if (provider.name().equalsIgnoreCase(value.substring(0, slash))) {
                    return new EmbeddingModelId(provider, value.substring(slash + 1));
                }
            }
        }
        throw new IllegalArgumentException("not an embedding model: '" + value + "', expected <provider>/<model>");
    }

    @Override
    public String toString() {
        return provider.name().toLowerCase(Locale.ROOT) + "/" + model;
    }
}
