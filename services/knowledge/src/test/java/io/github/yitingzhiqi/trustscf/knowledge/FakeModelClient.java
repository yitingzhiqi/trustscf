package io.github.yitingzhiqi.trustscf.knowledge;

import io.github.yitingzhiqi.trustscf.common.ai.ChatRequest;
import io.github.yitingzhiqi.trustscf.common.ai.ChatResult;
import io.github.yitingzhiqi.trustscf.common.ai.EmbeddingModelId;
import io.github.yitingzhiqi.trustscf.common.ai.EmbeddingRequest;
import io.github.yitingzhiqi.trustscf.common.ai.EmbeddingResult;
import io.github.yitingzhiqi.trustscf.common.ai.ModelClient;
import io.github.yitingzhiqi.trustscf.common.ai.ModelClientException;
import io.github.yitingzhiqi.trustscf.common.ai.ModelProvider;
import io.github.yitingzhiqi.trustscf.common.ai.RerankRequest;
import io.github.yitingzhiqi.trustscf.common.ai.RerankResult;
import io.github.yitingzhiqi.trustscf.common.ai.TokenUsage;
import io.github.yitingzhiqi.trustscf.common.ai.ToolChatRequest;
import io.github.yitingzhiqi.trustscf.common.ai.ToolChatResult;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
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
    private volatile ModelClientException.Kind rerankFailure;
    private final AtomicInteger rerankCalls = new AtomicInteger();

    /** Makes every call fail with this kind until {@code null} is set again. */
    public void fail(ModelClientException.Kind kind) {
        this.failure = kind;
    }

    /** Makes only rerank calls fail with this kind until {@code null} is set again. */
    public void failRerank(ModelClientException.Kind kind) {
        this.rerankFailure = kind;
    }

    private volatile java.util.function.Predicate<RerankRequest> rerankFailureWhen = r -> false;

    /** Makes only the rerank calls that match fail (e.g. only the document-level one). */
    public void failRerankWhen(java.util.function.Predicate<RerankRequest> when) {
        this.rerankFailureWhen = when;
    }

    private volatile java.util.concurrent.CountDownLatch embedGate;

    /** Makes embedding calls wait until the latch opens; {@code null} lets them through again. */
    public void holdEmbeddings(java.util.concurrent.CountDownLatch gate) {
        this.embedGate = gate;
    }

    private final Map<ModelProvider, ModelClientException.Kind> embeddingFailures = new ConcurrentHashMap<>();
    private final List<ModelProvider> embeddedBy = java.util.Collections.synchronizedList(new ArrayList<>());
    private volatile ModelProvider slowEmbeddings;
    private volatile java.util.function.Function<RerankRequest, ModelProvider> rerankedBy = r -> ModelProvider.QWEN;

    /** Makes the embedding calls to one vendor fail with this kind until {@code null} is set again. */
    public void failEmbeddings(ModelProvider provider, ModelClientException.Kind kind) {
        if (kind == null) {
            embeddingFailures.remove(provider);
        } else {
            embeddingFailures.put(provider, kind);
        }
    }

    /** Makes one vendor never answer embedding calls; the caller has to give up. {@code null} heals it. */
    public void hangEmbeddings(ModelProvider provider) {
        this.slowEmbeddings = provider;
    }

    /** The vendors asked for embeddings, failed calls included, in order. */
    public List<ModelProvider> embeddedBy() {
        return List.copyOf(embeddedBy);
    }

    /** Whom the rerank scores come from, as when the gateway falls back. */
    public void rerankedBy(java.util.function.Function<RerankRequest, ModelProvider> provider) {
        this.rerankedBy = provider;
    }

    public int rerankCalls() {
        return rerankCalls.get();
    }

    public int embedCalls() {
        return embedCalls.get();
    }

    public int embeddedTexts() {
        return embeddedTexts.get();
    }

    public int chatCalls() {
        return chatCalls.get();
    }

    /** The last chat request, so tests can check what reached the model. */
    public ChatRequest lastChat() {
        return lastChat;
    }

    /**
     * Answers like an obedient grounded model: picks the given passage that shares the most character bigrams with
     * the question and quotes it with its {@code [n]}; outputs {@code NO_ANSWER} when no passage shares enough.
     */
    @Override
    public ChatResult chat(ChatRequest request) {
        ModelClientException.Kind kind = failure;
        if (kind != null) {
            throw new ModelClientException(kind, ModelProvider.QWEN, 0, "simulated", null);
        }
        chatCalls.incrementAndGet();
        lastChat = request;
        String user = request.messages().getLast().text();
        java.util.regex.Matcher q = QUESTION.matcher(user);
        String question = q.find() ? q.group(1) : "";
        java.util.regex.Matcher p = PASSAGE.matcher(user);
        String best = null;
        String bestText = null;
        double bestScore = 0;
        while (p.find()) {
            double score = overlap(question, p.group(2));
            if (score > bestScore) {
                bestScore = score;
                best = p.group(1);
                bestText = p.group(2);
            }
        }
        String answer = best == null || bestScore < 0.3 ? "NO_ANSWER"
                : "依据资料：" + bestText.strip().lines().findFirst().orElse("") + "[" + best + "]";
        return new ChatResult(answer, ModelProvider.QWEN, "fake-chat", "stop", TokenUsage.NONE, Duration.ZERO);
    }

    private volatile java.util.concurrent.CountDownLatch streamGate;

    /** Makes a streamed answer wait after its text, before the call ends, until the latch opens. */
    public void holdStream(java.util.concurrent.CountDownLatch gate) {
        this.streamGate = gate;
    }

    /** The same answer as {@link #chat}, a few characters at a time. */
    @Override
    public ChatResult chatStream(ChatRequest request, java.util.function.Consumer<String> onText) {
        ChatResult result = chat(request);
        for (int i = 0; i < result.text().length(); i += 4) {
            onText.accept(result.text().substring(i, Math.min(i + 4, result.text().length())));
        }
        java.util.concurrent.CountDownLatch gate = streamGate;
        try {
            if (gate != null && !gate.await(20, java.util.concurrent.TimeUnit.SECONDS)) {
                throw new IllegalStateException("the test never opened the stream gate");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return result;
    }

    private static final java.util.regex.Pattern QUESTION =
            java.util.regex.Pattern.compile("<问题>\\n(.*?)\\n</问题>", java.util.regex.Pattern.DOTALL);
    private static final java.util.regex.Pattern PASSAGE = java.util.regex.Pattern.compile(
            "<资料 编号=\"(\\d+)\"[^>]*>\\n(.*?)\\n</资料>",
            java.util.regex.Pattern.DOTALL);
    private final AtomicInteger chatCalls = new AtomicInteger();
    private volatile ChatRequest lastChat;

    @Override
    public EmbeddingResult embed(EmbeddingRequest request) {
        EmbeddingModelId id = request.model();
        ModelProvider provider = id == null ? ModelProvider.QWEN : id.provider();
        embeddedBy.add(provider);
        ModelClientException.Kind kind = failure != null ? failure : embeddingFailures.get(provider);
        if (kind != null) {
            throw new ModelClientException(kind, provider, 0, "simulated", null);
        }
        if (provider == slowEmbeddings) {
            try {
                Thread.sleep(Duration.ofSeconds(30));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new ModelClientException(ModelClientException.Kind.UNAVAILABLE, provider, 0, "interrupted", e);
            }
        }
        embedCalls.incrementAndGet();
        java.util.concurrent.CountDownLatch gate = embedGate;
        if (gate != null) {
            try {
                gate.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new ModelClientException(ModelClientException.Kind.UNAVAILABLE, ModelProvider.QWEN, 0,
                        "interrupted", e);
            }
        }
        embeddedTexts.addAndGet(request.texts().size());
        int dims = request.dimensions() == null ? 1024 : request.dimensions();
        List<float[]> vectors = new ArrayList<>();
        for (String text : request.texts()) {
            vectors.add(vector(provider, text, dims));
        }
        return new EmbeddingResult(vectors, provider, "fake-embedding", dims, TokenUsage.NONE,
                Duration.ZERO);
    }

    /**
     * Scores each document by the share of the query's character bigrams it contains, so a document that
     * literally answers the query wins; good enough to tell a reranked order from the fused one.
     */
    @Override
    public RerankResult rerank(RerankRequest request) {
        ModelClientException.Kind kind = rerankFailure != null ? rerankFailure : failure;
        if (kind == null && rerankFailureWhen.test(request)) {
            kind = ModelClientException.Kind.UNAVAILABLE;
        }
        if (kind != null) {
            throw new ModelClientException(kind, ModelProvider.QWEN, 0, "simulated", null);
        }
        rerankCalls.incrementAndGet();
        List<RerankResult.Ranked> ranked = new ArrayList<>();
        for (int i = 0; i < request.documents().size(); i++) {
            ranked.add(new RerankResult.Ranked(i, overlap(request.query(), request.documents().get(i))));
        }
        ranked.sort(java.util.Comparator.comparingDouble(RerankResult.Ranked::score).reversed()
                .thenComparingInt(RerankResult.Ranked::index));
        int n = request.topN() == null ? ranked.size() : Math.min(request.topN(), ranked.size());
        return new RerankResult(ranked.subList(0, n), rerankedBy.apply(request), "fake-rerank", TokenUsage.NONE,
                Duration.ZERO);
    }

    static double overlap(String query, String document) {
        int total = 0;
        int found = 0;
        for (int i = 0; i + 1 < query.length(); i++) {
            total++;
            if (document.contains(query.substring(i, i + 2))) {
                found++;
            }
        }
        return total == 0 ? 0 : (double) found / total;
    }

    public static float[] vector(String text, int dims) {
        return vector(ModelProvider.QWEN, text, dims);
    }

    /** Every vendor has its own vector space: the same text gives unrelated vectors. */
    public static float[] vector(ModelProvider provider, String text, int dims) {
        int salt = provider == ModelProvider.QWEN ? 0 : provider.ordinal() * 104_729;
        float[] v = new float[dims];
        for (int i = 0; i + 1 < text.length(); i++) {
            int h = (text.charAt(i) * 31 + text.charAt(i + 1) + salt) & 0x7fffffff;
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

    @Override
    public ToolChatResult chatWithTools(ToolChatRequest request) {
        throw new UnsupportedOperationException();
    }
}
