package io.github.yitingzhiqi.trustscf.common.ai;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.springframework.ai.anthropic.AnthropicChatModel;
import org.springframework.ai.anthropic.AnthropicChatOptions;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.OpenAiEmbeddingModel;
import org.springframework.ai.openai.OpenAiEmbeddingOptions;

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

    private ModelClients() {
    }

    /**
     * @param qwenApiKey   DashScope key, or blank to leave Qwen (and embeddings) unwired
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

    /** Adds a DeepSeek chat backend when its key is present. */
    public static DefaultModelClient create(ModelClientProperties props, String qwenApiKey, String claudeApiKey,
            String openAiApiKey, String deepSeekApiKey) {
        List<ChatBackend> chat = new ArrayList<>();
        EmbeddingBackend embedding = null;
        RerankBackend rerank = null;
        if (hasText(qwenApiKey)) {
            chat.add(qwenChat(props, qwenApiKey));
            embedding = qwenEmbedding(props, qwenApiKey);
            ModelClientProperties.Qwen qwen = props.getQwen();
            rerank = new RerankBackend(ModelProvider.QWEN, qwen.getRerankBaseUrl(), qwenApiKey,
                    qwen.getRerankModel(), qwen.getRerankTimeout());
        }
        if (hasText(claudeApiKey)) {
            chat.add(claudeChat(props, claudeApiKey));
        }
        if (hasText(openAiApiKey)) {
            chat.add(openAiChat(props, openAiApiKey));
        }
        if (hasText(deepSeekApiKey)) {
            chat.add(deepSeekChat(props, deepSeekApiKey));
        }
        if (!EmbeddingRequest.SUPPORTED_DIMENSIONS.contains(props.getQwen().getEmbeddingDimensions())) {
            throw new IllegalArgumentException("trustscf.ai.qwen.embedding-dimensions must be one of "
                    + EmbeddingRequest.SUPPORTED_DIMENSIONS);
        }
        return new DefaultModelClient(chat, embedding, rerank, props.getDefaultChatProvider(), props.getMaxTokens(),
                props.getQwen().getEmbeddingDimensions());
    }

    private static ChatBackend qwenChat(ModelClientProperties props, String apiKey) {
        ModelClientProperties.Qwen qwen = props.getQwen();
        OpenAiChatModel model = OpenAiChatModel.builder()
                .options(OpenAiChatOptions.builder()
                        .baseUrl(qwen.getBaseUrl())
                        .apiKey(apiKey)
                        .model(qwen.getChatModel())
                        .timeout(props.getTimeout())
                        .maxRetries(props.getMaxRetries())
                        .build())
                .build();
        return new ChatBackend(ModelProvider.QWEN, model, qwen.getChatModel(),
                (maxTokens, temperature) -> OpenAiChatOptions.builder()
                        .model(qwen.getChatModel())
                        .maxTokens(maxTokens)
                        .temperature(temperature)
                        // Qwen3 hybrid models reject non-streaming calls with thinking on.
                        .extraBody(Map.of("enable_thinking", false)));
    }

    private static EmbeddingBackend qwenEmbedding(ModelClientProperties props, String apiKey) {
        ModelClientProperties.Qwen qwen = props.getQwen();
        OpenAiEmbeddingModel model = OpenAiEmbeddingModel.builder()
                .options(OpenAiEmbeddingOptions.builder()
                        .baseUrl(qwen.getBaseUrl())
                        .apiKey(apiKey)
                        .model(qwen.getEmbeddingModel())
                        .timeout(props.getTimeout())
                        .maxRetries(props.getMaxRetries())
                        .encodingFormat(OpenAiEmbeddingOptions.EncodingFormat.FLOAT)
                        .build())
                .build();
        return new EmbeddingBackend(ModelProvider.QWEN, model, qwen.getEmbeddingModel(), qwen.getEmbeddingBatchSize(),
                dimensions -> OpenAiEmbeddingOptions.builder()
                        .model(qwen.getEmbeddingModel())
                        // DashScope compatible mode only accepts float; the SDK may default to base64.
                        .encodingFormat(OpenAiEmbeddingOptions.EncodingFormat.FLOAT)
                        .dimensions(dimensions)
                        .build());
    }

    private static ChatBackend claudeChat(ModelClientProperties props, String apiKey) {
        ModelClientProperties.Claude claude = props.getClaude();
        AnthropicChatModel model = AnthropicChatModel.builder()
                .options(AnthropicChatOptions.builder()
                        .baseUrl(claude.getBaseUrl())
                        .apiKey(apiKey)
                        .model(claude.getChatModel())
                        .timeout(props.getTimeout())
                        .maxRetries(props.getMaxRetries())
                        .build())
                .build();
        return new ChatBackend(ModelProvider.CLAUDE, model, claude.getChatModel(),
                (maxTokens, temperature) -> AnthropicChatOptions.builder()
                        .model(claude.getChatModel())
                        .maxTokens(maxTokens)
                        .temperature(temperature));
    }

    private static ChatBackend openAiChat(ModelClientProperties props, String apiKey) {
        ModelClientProperties.OpenAi openai = props.getOpenai();
        OpenAiChatModel model = OpenAiChatModel.builder()
                .options(OpenAiChatOptions.builder()
                        .baseUrl(openai.getBaseUrl())
                        .apiKey(apiKey)
                        .model(openai.getChatModel())
                        .timeout(props.getTimeout())
                        .maxRetries(props.getMaxRetries())
                        .build())
                .build();
        String effort = hasText(openai.getReasoningEffort()) ? openai.getReasoningEffort() : null;
        return new ChatBackend(ModelProvider.OPENAI, model, openai.getChatModel(),
                (maxTokens, temperature) -> OpenAiChatOptions.builder()
                        .model(openai.getChatModel())
                        // GPT-5 family rejects max_tokens; the limit includes reasoning tokens.
                        .maxCompletionTokens(maxTokens)
                        // Reasoning models only accept the default temperature, so send one only when asked.
                        .temperature(temperature)
                        .reasoningEffort(effort));
    }

    private static ChatBackend deepSeekChat(ModelClientProperties props, String apiKey) {
        ModelClientProperties.DeepSeek deepseek = props.getDeepseek();
        OpenAiChatModel model = OpenAiChatModel.builder()
                .options(OpenAiChatOptions.builder()
                        .baseUrl(deepseek.getBaseUrl())
                        .apiKey(apiKey)
                        .model(deepseek.getChatModel())
                        .timeout(props.getTimeout())
                        .maxRetries(props.getMaxRetries())
                        .build())
                .build();
        return new ChatBackend(ModelProvider.DEEPSEEK, model, deepseek.getChatModel(),
                (maxTokens, temperature) -> OpenAiChatOptions.builder()
                        .model(deepseek.getChatModel())
                        .maxTokens(maxTokens)
                        .temperature(temperature)
                        // The tool loop does not replay the reasoning_content required by DeepSeek thinking mode.
                        .extraBody(Map.of("thinking", Map.of("type", "disabled"))));
    }

    static boolean hasText(String s) {
        return s != null && !s.isBlank();
    }
}
