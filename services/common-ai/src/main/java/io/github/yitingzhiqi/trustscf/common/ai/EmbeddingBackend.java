package io.github.yitingzhiqi.trustscf.common.ai;

import java.util.ArrayList;
import java.util.List;
import org.springframework.ai.embedding.Embedding;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.embedding.EmbeddingOptions;
import org.springframework.ai.embedding.EmbeddingResponse;
import org.springframework.ai.chat.metadata.Usage;

/** The embedding model, called in batches the provider accepts; vectors come back in input order. */
final class EmbeddingBackend {

    /** Builds per-request options carrying the model and the dimensions. */
    interface OptionsFactory {
        EmbeddingOptions create(String model, int dimensions);
    }

    private final ModelProvider provider;
    private final EmbeddingModel model;
    private final String defaultModel;
    private final int batchSize;
    private final OptionsFactory options;

    EmbeddingBackend(ModelProvider provider, EmbeddingModel model, String defaultModel, int batchSize,
            OptionsFactory options) {
        if (batchSize < 1) {
            throw new IllegalArgumentException("batchSize must be positive");
        }
        this.provider = provider;
        this.model = model;
        this.defaultModel = defaultModel;
        this.batchSize = batchSize;
        this.options = options;
    }

    ModelProvider provider() {
        return provider;
    }

    /** @param requestedModel {@code null} means the configured one */
    EmbeddingResult call(List<String> texts, String requestedModel, int dimensions) {
        String modelName = requestedModel == null ? defaultModel : requestedModel;
        List<float[]> vectors = new ArrayList<>(texts.size());
        TokenUsage total = TokenUsage.NONE;
        for (int from = 0; from < texts.size(); from += batchSize) {
            List<String> batch = texts.subList(from, Math.min(from + batchSize, texts.size()));
            EmbeddingResponse response = model.call(
                    new org.springframework.ai.embedding.EmbeddingRequest(batch, options.create(modelName, dimensions)));
            List<Embedding> results = response == null ? List.of() : response.getResults();
            if (results.size() != batch.size()) {
                throw new ModelClientException(ModelClientException.Kind.INVALID_RESPONSE, provider, 0,
                        "expected " + batch.size() + " vectors, got " + results.size(), null);
            }
            float[][] ordered = new float[batch.size()][];
            for (Embedding e : results) {
                int index = e.getIndex();
                if (index < 0 || index >= ordered.length || ordered[index] != null) {
                    throw new ModelClientException(ModelClientException.Kind.INVALID_RESPONSE, provider, 0,
                            "bad vector index " + index, null);
                }
                if (e.getOutput().length != dimensions) {
                    throw new ModelClientException(ModelClientException.Kind.INVALID_RESPONSE, provider, 0,
                            "expected " + dimensions + " dimensions, got " + e.getOutput().length, null);
                }
                ordered[index] = e.getOutput();
            }
            vectors.addAll(List.of(ordered));
            Usage usage = response.getMetadata().getUsage();
            if (usage != null && usage.getPromptTokens() != null) {
                total = total.plus(new TokenUsage(usage.getPromptTokens(), 0));
            }
        }
        return new EmbeddingResult(vectors, provider, modelName, dimensions, total, null);
    }
}
