package io.github.yitingzhiqi.trustscf.common.ai;

import java.time.Duration;
import java.util.EnumMap;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Routes chat and embedding requests to the requested (or default) provider, measures latency, translates failures and logs one line per call with provider, model,
 * latency and token counts. Prompts and answers are never logged.
 */
public final class DefaultModelClient implements ModelClient {

    private static final Logger log = LoggerFactory.getLogger(DefaultModelClient.class);

    private final Map<ModelProvider, ChatBackend> chat = new EnumMap<>(ModelProvider.class);
    private final Map<ModelProvider, EmbeddingBackend> embeddings = new EnumMap<>(ModelProvider.class);
    private final RerankBackend rerank;
    private final ModelProvider defaultChatProvider;
    private final int defaultMaxTokens;
    private final int defaultDimensions;

    DefaultModelClient(Iterable<ChatBackend> chatBackends, Iterable<EmbeddingBackend> embeddingBackends,
            RerankBackend rerank, ModelProvider defaultChatProvider, int defaultMaxTokens, int defaultDimensions) {
        for (ChatBackend backend : chatBackends) {
            chat.put(backend.provider(), backend);
        }
        for (EmbeddingBackend backend : embeddingBackends) {
            embeddings.put(backend.provider(), backend);
        }
        this.rerank = rerank;
        this.defaultChatProvider = defaultChatProvider;
        this.defaultMaxTokens = defaultMaxTokens;
        this.defaultDimensions = defaultDimensions;
    }

    /** Providers that have a key and can be called. */
    public java.util.Set<ModelProvider> configuredChatProviders() {
        return java.util.Collections.unmodifiableSet(chat.keySet());
    }

    @Override
    public ChatResult chat(ChatRequest request) {
        ModelProvider provider = request.provider() != null ? request.provider() : defaultChatProvider;
        ChatBackend backend = chat.get(provider);
        if (backend == null) {
            throw notConfigured(provider);
        }
        int maxTokens = request.maxTokens() != null ? request.maxTokens() : defaultMaxTokens;
        Timed<ChatResult> timed = timed(provider, () -> backend.call(request, maxTokens));
        ChatResult r = timed.value();
        log.info("model chat provider={} model={} latencyMs={} inputTokens={} outputTokens={} finish={}",
                provider, r.model(), timed.latency().toMillis(), r.usage().inputTokens(), r.usage().outputTokens(),
                r.finishReason());
        return new ChatResult(r.text(), r.provider(), r.model(), r.finishReason(), r.usage(), timed.latency());
    }

    @Override
    public ChatResult chatStream(ChatRequest request, Consumer<String> onText) {
        ModelProvider provider = request.provider() != null ? request.provider() : defaultChatProvider;
        ChatBackend backend = chat.get(provider);
        if (backend == null) {
            throw notConfigured(provider);
        }
        int maxTokens = request.maxTokens() != null ? request.maxTokens() : defaultMaxTokens;
        long start = System.nanoTime();
        long[] firstText = {-1};
        Timed<ChatResult> timed = timed(provider, () -> backend.stream(request, maxTokens, text -> {
            if (firstText[0] < 0) {
                firstText[0] = Duration.ofNanos(System.nanoTime() - start).toMillis();
            }
            try {
                onText.accept(text);
            } catch (RuntimeException e) {
                throw new ListenerFailure(e);
            }
        }));
        ChatResult r = timed.value();
        log.info("model chat-stream provider={} model={} firstTextMs={} latencyMs={} inputTokens={} outputTokens={} "
                + "finish={}", provider, r.model(), firstText[0], timed.latency().toMillis(), r.usage().inputTokens(),
                r.usage().outputTokens(), r.finishReason());
        return new ChatResult(r.text(), r.provider(), r.model(), r.finishReason(), r.usage(), timed.latency());
    }

    /** Tells an exception of the caller's own listener from a failure of the model. */
    private static final class ListenerFailure extends RuntimeException {
        private static final long serialVersionUID = 1L;

        private final RuntimeException original;

        ListenerFailure(RuntimeException original) {
            super(original);
            this.original = original;
        }
    }

    @Override
    public ToolChatResult chatWithTools(ToolChatRequest request) {
        ChatRequest chatRequest = request.chat();
        ModelProvider provider = chatRequest.provider() != null ? chatRequest.provider() : defaultChatProvider;
        ChatBackend backend = chat.get(provider);
        if (backend == null) {
            throw notConfigured(provider);
        }
        int maxTokens = chatRequest.maxTokens() != null ? chatRequest.maxTokens() : defaultMaxTokens;
        Timed<ToolChatResult> timed = timed(provider, () -> backend.callWithTools(request, maxTokens));
        ToolChatResult r = timed.value();
        log.info("model tool-chat provider={} model={} latencyMs={} turns={} toolCalls={} failedToolCalls={} "
                + "outcome={} inputTokens={} outputTokens={}", provider, r.model(), timed.latency().toMillis(),
                r.modelTurns(), r.steps().size(), r.steps().stream().filter(ToolStep::failed).count(), r.outcome(),
                r.usage().inputTokens(), r.usage().outputTokens());
        return new ToolChatResult(r.text(), r.outcome(), r.provider(), r.model(), r.finishReason(), r.modelTurns(),
                r.steps(), r.usage(), timed.latency());
    }

    @Override
    public EmbeddingResult embed(EmbeddingRequest request) {
        ModelProvider provider = request.model() != null ? request.model().provider() : ModelProvider.QWEN;
        EmbeddingBackend embedding = embeddings.get(provider);
        if (embedding == null) {
            throw notConfigured(provider);
        }
        String model = request.model() != null ? request.model().model() : null;
        int dimensions = request.dimensions() != null ? request.dimensions() : defaultDimensions;
        Timed<EmbeddingResult> timed = timed(provider, () -> embedding.call(request.texts(), model, dimensions));
        EmbeddingResult r = timed.value();
        log.info("model embed provider={} model={} latencyMs={} texts={} dimensions={} inputTokens={}",
                r.provider(), r.model(), timed.latency().toMillis(), r.vectors().size(), dimensions,
                r.usage().inputTokens());
        return new EmbeddingResult(r.vectors(), r.provider(), r.model(), r.dimensions(), r.usage(), timed.latency());
    }

    @Override
    public RerankResult rerank(RerankRequest request) {
        if (rerank == null) {
            throw notConfigured(ModelProvider.QWEN);
        }
        Timed<RerankResult> timed = timed(rerank.provider(), () -> rerank.call(request));
        RerankResult r = timed.value();
        log.info("model rerank provider={} model={} latencyMs={} documents={} returned={} inputTokens={}",
                r.provider(), r.model(), timed.latency().toMillis(), request.documents().size(), r.results().size(),
                r.usage().inputTokens());
        return new RerankResult(r.results(), r.provider(), r.model(), r.usage(), timed.latency());
    }

    private record Timed<T>(T value, Duration latency) {
    }

    private static <T> Timed<T> timed(ModelProvider provider, Supplier<T> call) {
        long start = System.nanoTime();
        try {
            T value = call.get();
            return new Timed<>(value, Duration.ofNanos(System.nanoTime() - start));
        } catch (ListenerFailure e) {
            log.info("model stream stopped by the caller provider={} latencyMs={}", provider,
                    Duration.ofNanos(System.nanoTime() - start).toMillis());
            throw e.original;
        } catch (RuntimeException e) {
            ModelClientException translated = ErrorTranslator.translate(provider, e);
            log.warn("model call failed provider={} kind={} status={} latencyMs={}", provider, translated.kind(),
                    translated.statusCode(), Duration.ofNanos(System.nanoTime() - start).toMillis());
            throw translated;
        }
    }

    private static ModelClientException notConfigured(ModelProvider provider) {
        return new ModelClientException(ModelClientException.Kind.NOT_CONFIGURED, provider, 0,
                "no API key configured (see ADR-0014)", null);
    }
}
