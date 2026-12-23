package io.github.yitingzhiqi.trustscf.common.ai;

import io.micrometer.observation.ObservationRegistry;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.ai.anthropic.AnthropicChatModel;
import org.springframework.ai.anthropic.AnthropicChatOptions;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.OpenAiEmbeddingModel;
import org.springframework.ai.openai.OpenAiEmbeddingOptions;
import org.springframework.ai.openai.http.okhttp.OpenAiHttpClientBuilderCustomizer;

/**
 * Builds a {@link DefaultModelClient} from properties and keys, without Spring (the
 * auto-configuration and the tests both use it).
 *
 * <p>Base URL and API key are always passed explicitly. If either were left {@code null}, the
 * vendor setup code would fall back to {@code OPENAI_BASE_URL}/{@code ANTHROPIC_BASE_URL} and
 * {@code ANTHROPIC_API_KEY} from the process environment, which on a developer machine or a Claude
 * Code session may point somewhere else entirely (ADR-0014).
 */
public final class ModelClients {

    private static final String GATEWAY_KEY = "gateway-placeholder";

    private record Gateway(String url, String callerId) {
        String model(ModelProvider provider, String name) {
            return provider.name().toLowerCase(Locale.ROOT) + "/" + name;
        }

        Map<String, String> headers() {
            return Map.of("X-Caller-Id", callerId);
        }
    }

    private ModelClients() {
    }

    /**
     * @param qwenApiKey   DashScope key, or blank to leave Qwen (chat, embeddings, rerank) unwired
     * @param claudeApiKey Anthropic key, or blank to leave Claude unwired
     */
    public static DefaultModelClient create(ModelClientProperties props, String qwenApiKey, String claudeApiKey) {
        return create(props, qwenApiKey, claudeApiKey, null);
    }

    /** As {@link #create(ModelClientProperties, String, String)}, plus an OpenAI key (blank leaves OpenAI unwired). */
    public static DefaultModelClient create(ModelClientProperties props, String qwenApiKey, String claudeApiKey,
            String openAiApiKey) {
        return create(props, qwenApiKey, claudeApiKey, openAiApiKey, null);
    }

    /** In direct mode, adds a DeepSeek chat backend when its key is present. */
    public static DefaultModelClient create(ModelClientProperties props, String qwenApiKey, String claudeApiKey,
            String openAiApiKey, String deepSeekApiKey) {
        return create(props, qwenApiKey, claudeApiKey, openAiApiKey, deepSeekApiKey, ObservationRegistry.NOOP);
    }

    /** As above, and reports chat calls and tool executions to {@code observations} (ADR-0038). */
    static DefaultModelClient create(ModelClientProperties props, String qwenApiKey, String claudeApiKey,
            String openAiApiKey, String deepSeekApiKey, ObservationRegistry observations) {
        if (props.getGateway().isEnabled()) {
            return createViaGateway(props, props.getGateway().getBaseUrl(), props.getGateway().getCallerId(),
                    observations);
        }
        return create(props, qwenApiKey, claudeApiKey, openAiApiKey, deepSeekApiKey, null, observations);
    }

    static DefaultModelClient createViaGateway(ModelClientProperties props, String baseUrl, String callerId,
            ObservationRegistry observations) {
        if (!hasText(baseUrl)) {
            throw new IllegalArgumentException("trustscf.ai.gateway.base-url is required in gateway mode");
        }
        if (callerId == null || !callerId.matches("[A-Za-z0-9:._-]{1,64}")) {
            throw new IllegalArgumentException("trustscf.ai.gateway.caller-id must match [A-Za-z0-9:._-]{1,64}");
        }
        String url = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        return create(props, GATEWAY_KEY, null, GATEWAY_KEY, GATEWAY_KEY, new Gateway(url + "/v1", callerId),
                observations);
    }

    private static DefaultModelClient create(ModelClientProperties props, String qwenApiKey, String claudeApiKey,
            String openAiApiKey, String deepSeekApiKey, Gateway gateway, ObservationRegistry observations) {
        List<ChatBackend> chat = new ArrayList<>();
        List<EmbeddingBackend> embeddings = new ArrayList<>();
        RerankBackend rerank = null;
        if (hasText(qwenApiKey)) {
            chat.add(qwenChat(props, qwenApiKey, gateway, observations));
            embeddings.add(qwenEmbedding(props, qwenApiKey, gateway));
            ModelClientProperties.Qwen qwen = props.getQwen();
            String rerankUrl = gateway == null ? qwen.getRerankBaseUrl() : gateway.url();
            rerank = new RerankBackend(ModelProvider.QWEN, rerankUrl, qwenApiKey, qwen.getRerankModel(),
                    qwen.getRerankTimeout(), gateway == null ? null : gateway.callerId());
        }
        if (hasText(claudeApiKey)) {
            chat.add(claudeChat(props, claudeApiKey, observations));
        }
        if (hasText(openAiApiKey)) {
            chat.add(openAiChat(props, openAiApiKey, gateway, observations));
            embeddings.add(openAiEmbedding(props, openAiApiKey, gateway));
        }
        if (hasText(deepSeekApiKey)) {
            chat.add(deepSeekChat(props, deepSeekApiKey, gateway, observations));
        }
        if (!EmbeddingRequest.SUPPORTED_DIMENSIONS.contains(props.getQwen().getEmbeddingDimensions())) {
            throw new IllegalArgumentException("trustscf.ai.qwen.embedding-dimensions must be one of "
                    + EmbeddingRequest.SUPPORTED_DIMENSIONS);
        }
        return new DefaultModelClient(chat, embeddings, rerank, props.getDefaultChatProvider(), props.getMaxTokens(),
                props.getQwen().getEmbeddingDimensions());
    }

    /**
     * Through llm-gateway the HTTP call gets its own span and carries {@code traceparent}, so the gateway joins the
     * trace. A vendor gets neither: our trace ids are none of its business (ADR-0038).
     */
    private static OpenAiHttpClientBuilderCustomizer httpObservations(Gateway gateway,
            ObservationRegistry observations) {
        return http -> http.observationRegistry(gateway == null ? ObservationRegistry.NOOP : observations);
    }

    private static ChatBackend qwenChat(ModelClientProperties props, String apiKey, Gateway gateway,
            ObservationRegistry observations) {
        ModelClientProperties.Qwen qwen = props.getQwen();
        String modelName = gateway == null ? qwen.getChatModel() : gateway.model(ModelProvider.QWEN, qwen.getChatModel());
        OpenAiChatModel model = OpenAiChatModel.builder()
                .observationRegistry(observations)
                .httpClientBuilderCustomizer(httpObservations(gateway, observations))
                .options(OpenAiChatOptions.builder()
                        .baseUrl(gateway == null ? qwen.getBaseUrl() : gateway.url())
                        .apiKey(apiKey)
                        .customHeaders(gateway == null ? Map.of() : gateway.headers())
                        .model(modelName)
                        .timeout(props.getTimeout())
                        .maxRetries(props.getMaxRetries())
                        .build())
                .build();
        return new ChatBackend(ModelProvider.QWEN, model, qwen.getChatModel(), observations,
                (maxTokens, request) -> OpenAiChatOptions.builder()
                        .model(modelName)
                        .maxTokens(maxTokens)
                        .temperature(request.temperature())
                        .seed(request.seed())
                        // Qwen3 hybrid models reject non-streaming calls with thinking on.
                        .extraBody(Map.of("enable_thinking", false)));
    }

    private static EmbeddingBackend qwenEmbedding(ModelClientProperties props, String apiKey, Gateway gateway) {
        ModelClientProperties.Qwen qwen = props.getQwen();
        return embedding(props, ModelProvider.QWEN, qwen.getBaseUrl(), apiKey, qwen.getEmbeddingModel(),
                qwen.getEmbeddingBatchSize(), gateway);
    }

    private static EmbeddingBackend openAiEmbedding(ModelClientProperties props, String apiKey, Gateway gateway) {
        ModelClientProperties.OpenAi openai = props.getOpenai();
        return embedding(props, ModelProvider.OPENAI, openai.getBaseUrl(), apiKey, openai.getEmbeddingModel(),
                openai.getEmbeddingBatchSize(), gateway);
    }

    private static EmbeddingBackend embedding(ModelClientProperties props, ModelProvider provider, String baseUrl,
            String apiKey, String defaultModel, int batchSize, Gateway gateway) {
        OpenAiEmbeddingModel model = OpenAiEmbeddingModel.builder()
                .options(OpenAiEmbeddingOptions.builder()
                        .baseUrl(gateway == null ? baseUrl : gateway.url())
                        .apiKey(apiKey)
                        .customHeaders(gateway == null ? Map.of() : gateway.headers())
                        .model(gateway == null ? defaultModel : gateway.model(provider, defaultModel))
                        .timeout(props.getTimeout())
                        .maxRetries(props.getMaxRetries())
                        .encodingFormat(OpenAiEmbeddingOptions.EncodingFormat.FLOAT)
                        .build())
                .build();
        return new EmbeddingBackend(provider, model, defaultModel, batchSize,
                (name, dimensions) -> OpenAiEmbeddingOptions.builder()
                        .model(gateway == null ? name : gateway.model(provider, name))
                        // DashScope compatible mode only accepts float; the SDK may default to base64.
                        .encodingFormat(OpenAiEmbeddingOptions.EncodingFormat.FLOAT)
                        .dimensions(dimensions)
                        .build());
    }

    private static ChatBackend claudeChat(ModelClientProperties props, String apiKey,
            ObservationRegistry observations) {
        ModelClientProperties.Claude claude = props.getClaude();
        AnthropicChatModel model = AnthropicChatModel.builder()
                .observationRegistry(observations)
                // Always a direct call to the vendor, see httpObservations.
                .httpClientBuilderCustomizer(http -> http.observationRegistry(ObservationRegistry.NOOP))
                .options(AnthropicChatOptions.builder()
                        .baseUrl(claude.getBaseUrl())
                        .apiKey(apiKey)
                        .model(claude.getChatModel())
                        .timeout(props.getTimeout())
                        .maxRetries(props.getMaxRetries())
                        .build())
                .build();
        return new ChatBackend(ModelProvider.CLAUDE, model, claude.getChatModel(), observations,
                (maxTokens, request) -> AnthropicChatOptions.builder()
                        .model(claude.getChatModel())
                        // Current Claude models answer 400 to any temperature but the default (ADR-0035).
                        .maxTokens(maxTokens));
    }

    private static ChatBackend openAiChat(ModelClientProperties props, String apiKey, Gateway gateway,
            ObservationRegistry observations) {
        ModelClientProperties.OpenAi openai = props.getOpenai();
        String modelName = gateway == null ? openai.getChatModel() : gateway.model(ModelProvider.OPENAI, openai.getChatModel());
        OpenAiChatModel model = OpenAiChatModel.builder()
                .observationRegistry(observations)
                .httpClientBuilderCustomizer(httpObservations(gateway, observations))
                .options(OpenAiChatOptions.builder()
                        .baseUrl(gateway == null ? openai.getBaseUrl() : gateway.url())
                        .apiKey(apiKey)
                        .customHeaders(gateway == null ? Map.of() : gateway.headers())
                        .model(modelName)
                        .timeout(props.getTimeout())
                        .maxRetries(props.getMaxRetries())
                        .build())
                .build();
        String effort = hasText(openai.getReasoningEffort()) ? openai.getReasoningEffort() : null;
        boolean reasoning = effort != null && !"none".equalsIgnoreCase(effort);
        return new ChatBackend(ModelProvider.OPENAI, model, openai.getChatModel(), observations,
                (maxTokens, request) -> OpenAiChatOptions.builder()
                        .model(modelName)
                        // GPT-5 family rejects max_tokens; the limit includes reasoning tokens.
                        .maxCompletionTokens(maxTokens)
                        // With reasoning on, only the default temperature is accepted (HTTP 400 otherwise).
                        .temperature(reasoning ? null : request.temperature())
                        .reasoningEffort(effort));
    }

    private static ChatBackend deepSeekChat(ModelClientProperties props, String apiKey, Gateway gateway,
            ObservationRegistry observations) {
        ModelClientProperties.DeepSeek deepseek = props.getDeepseek();
        String modelName = gateway == null ? deepseek.getChatModel() : gateway.model(ModelProvider.DEEPSEEK, deepseek.getChatModel());
        OpenAiChatModel model = OpenAiChatModel.builder()
                .observationRegistry(observations)
                .httpClientBuilderCustomizer(httpObservations(gateway, observations))
                .options(OpenAiChatOptions.builder()
                        .baseUrl(gateway == null ? deepseek.getBaseUrl() : gateway.url())
                        .apiKey(apiKey)
                        .customHeaders(gateway == null ? Map.of() : gateway.headers())
                        .model(modelName)
                        .timeout(props.getTimeout())
                        .maxRetries(props.getMaxRetries())
                        .build())
                .build();
        return new ChatBackend(ModelProvider.DEEPSEEK, model, deepseek.getChatModel(), observations,
                (maxTokens, request) -> OpenAiChatOptions.builder()
                        .model(modelName)
                        .maxTokens(maxTokens)
                        .temperature(request.temperature())
                        // The tool loop does not replay the reasoning_content required by DeepSeek thinking mode.
                        .extraBody(Map.of("thinking", Map.of("type", "disabled"))));
    }

    static boolean hasText(String s) {
        return s != null && !s.isBlank();
    }
}
