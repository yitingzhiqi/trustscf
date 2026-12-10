package io.github.yitingzhiqi.trustscf.knowledge;

import io.github.yitingzhiqi.trustscf.common.ai.ChatRequest;
import io.github.yitingzhiqi.trustscf.common.ai.ChatResult;
import io.github.yitingzhiqi.trustscf.common.ai.EmbeddingRequest;
import io.github.yitingzhiqi.trustscf.common.ai.EmbeddingResult;
import io.github.yitingzhiqi.trustscf.common.ai.ModelClient;
import io.github.yitingzhiqi.trustscf.common.ai.ModelClientException;
import io.github.yitingzhiqi.trustscf.common.ai.ModelProvider;
import io.github.yitingzhiqi.trustscf.common.ai.TokenUsage;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Stands in for the embedding model until a real key is configured: no network, no cost. Vectors are hashed
 * character bigrams, L2-normalised, so texts sharing words are close and identical texts are identical; enough
 * to prove that the right vector is stored under the right chunk id. Can simulate an outage or a missing key.
 */
public final class FakeModelClient implements ModelClient {

    private final AtomicInteger embedCalls = new AtomicInteger();
    private final AtomicInteger embeddedTexts = new AtomicInteger();
    private volatile ModelClientException.Kind failure;

    /** Makes every call fail with this kind until {@code null} is set again. */
    public void fail(ModelClientException.Kind kind) {
        this.failure = kind;
    }

    public int embedCalls() {
        return embedCalls.get();
    }

    public int embeddedTexts() {
        return embeddedTexts.get();
    }

    @Override
    public ChatResult chat(ChatRequest request) {
        throw new UnsupportedOperationException("chat is not used by the indexer");
    }

    @Override
    public EmbeddingResult embed(EmbeddingRequest request) {
        ModelClientException.Kind kind = failure;
        if (kind != null) {
            throw new ModelClientException(kind, ModelProvider.QWEN, 0, "simulated", null);
        }
        embedCalls.incrementAndGet();
        embeddedTexts.addAndGet(request.texts().size());
        int dims = request.dimensions() == null ? 1024 : request.dimensions();
        List<float[]> vectors = new ArrayList<>();
        for (String text : request.texts()) {
            vectors.add(vector(text, dims));
        }
        return new EmbeddingResult(vectors, ModelProvider.QWEN, "fake-embedding", dims, TokenUsage.NONE,
                Duration.ZERO);
    }

    public static float[] vector(String text, int dims) {
        float[] v = new float[dims];
        for (int i = 0; i + 1 < text.length(); i++) {
            int h = (text.charAt(i) * 31 + text.charAt(i + 1)) & 0x7fffffff;
            v[h % dims] += 1f;
        }
        v[0] += 0.001f; // never the zero vector, which cosine similarity cannot handle
        double norm = 0;
        for (float x : v) {
            norm += x * x;
        }
        float scale = (float) (1 / Math.sqrt(norm));
        for (int i = 0; i < dims; i++) {
            v[i] *= scale;
        }
        return v;
    }
}
