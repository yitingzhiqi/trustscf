package io.github.yitingzhiqi.trustscf.common.ai;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * {@code trustscf.ai.*}. API keys are never written in YAML or Nacos (ADR-0014): leave
 * {@code api-key} empty and set {@code TRUSTSCF_DASHSCOPE_API_KEY} / {@code TRUSTSCF_ANTHROPIC_API_KEY} /
 * {@code TRUSTSCF_OPENAI_API_KEY} / {@code TRUSTSCF_DEEPSEEK_API_KEY}
 * in the host's {@code .env} (or the cloud session's environment). A provider without a key is
 * simply not wired, and calls to it fail with {@link ModelClientException.Kind#NOT_CONFIGURED}.
 */
@ConfigurationProperties("trustscf.ai")
public class ModelClientProperties {

    /** Provider used when a {@link ChatRequest} does not name one. */
    private ModelProvider defaultChatProvider = ModelProvider.QWEN;

    /** Per-request timeout, connection set-up included. DashScope from the US needs ~1 s just for TLS. */
    private Duration timeout = Duration.ofSeconds(60);

    /** Retries inside the vendor SDK (429, 5xx, timeouts, with backoff). 0 disables them. */
    private int maxRetries = 2;

    /** Answer token limit when the request does not set one. */
    private int maxTokens = 1024;

    private final Gateway gateway = new Gateway();

    private final Qwen qwen = new Qwen();

    private final Claude claude = new Claude();

    private final OpenAi openai = new OpenAi();

    private final DeepSeek deepseek = new DeepSeek();

    public static class Gateway {
        private boolean enabled;
        private String baseUrl;
        private String callerId;

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
        public String getBaseUrl() { return baseUrl; }
        public void setBaseUrl(String baseUrl) { this.baseUrl = baseUrl; }
        public String getCallerId() { return callerId; }
        public void setCallerId(String callerId) { this.callerId = callerId; }
    }

    public static class Qwen {
        private String apiKey;
        /** Beijing region, OpenAI-compatible mode. The SDK appends {@code /chat/completions}. */
        private String baseUrl = "https://dashscope.aliyuncs.com/compatible-mode/v1";
        private String chatModel = "qwen-plus";
        private String embeddingModel = "text-embedding-v4";
        private int embeddingDimensions = 1024;
        /** text-embedding-v4 accepts at most 10 texts per request. */
        private int embeddingBatchSize = 10;
        /** OpenAI-style rerank endpoint (ADR-0007); the client appends {@code /reranks}. */
        private String rerankBaseUrl = "https://dashscope.aliyuncs.com/compatible-api/v1";
        private String rerankModel = "qwen3-rerank";
        /** Rerank sits on the search path and has a fallback, so it gets a short timeout and no retries. */
        private Duration rerankTimeout = Duration.ofSeconds(10);

        public String getApiKey() { return apiKey; }
        public void setApiKey(String apiKey) { this.apiKey = apiKey; }
        public String getBaseUrl() { return baseUrl; }
        public void setBaseUrl(String baseUrl) { this.baseUrl = baseUrl; }
        public String getChatModel() { return chatModel; }
        public void setChatModel(String chatModel) { this.chatModel = chatModel; }
        public String getEmbeddingModel() { return embeddingModel; }
        public void setEmbeddingModel(String embeddingModel) { this.embeddingModel = embeddingModel; }
        public int getEmbeddingDimensions() { return embeddingDimensions; }
        public void setEmbeddingDimensions(int embeddingDimensions) { this.embeddingDimensions = embeddingDimensions; }
        public int getEmbeddingBatchSize() { return embeddingBatchSize; }
        public void setEmbeddingBatchSize(int embeddingBatchSize) { this.embeddingBatchSize = embeddingBatchSize; }
        public String getRerankBaseUrl() { return rerankBaseUrl; }
        public void setRerankBaseUrl(String rerankBaseUrl) { this.rerankBaseUrl = rerankBaseUrl; }
        public String getRerankModel() { return rerankModel; }
        public void setRerankModel(String rerankModel) { this.rerankModel = rerankModel; }
        public Duration getRerankTimeout() { return rerankTimeout; }
        public void setRerankTimeout(Duration rerankTimeout) { this.rerankTimeout = rerankTimeout; }
    }

    public static class Claude {
        private String apiKey;
        /** The SDK appends {@code /v1/messages}. Always set explicitly, see ADR-0014. */
        private String baseUrl = "https://api.anthropic.com";
        private String chatModel = "claude-haiku-5-5";

        public String getApiKey() { return apiKey; }
        public void setApiKey(String apiKey) { this.apiKey = apiKey; }
        public String getBaseUrl() { return baseUrl; }
        public void setBaseUrl(String baseUrl) { this.baseUrl = baseUrl; }
        public String getChatModel() { return chatModel; }
        public void setChatModel(String chatModel) { this.chatModel = chatModel; }
    }

    public static class OpenAi {
        private String apiKey;
        /** The SDK appends {@code /chat/completions}. Always set explicitly, see ADR-0014. */
        private String baseUrl = "https://api.openai.com/v1";
        /** The T207 judge model (user's choice, 2026-12-10). */
        private String chatModel = "gpt-5.5";
        /** {@code none|minimal|low|medium|high|xhigh}, sent as {@code reasoning_effort}; blank leaves the model default. */
        private String reasoningEffort = "medium";
        /** Used when an {@link EmbeddingRequest} names no model of its own (ADR-0047). */
        private String embeddingModel = "text-embedding-3-large";
        /** The API takes up to 2048 texts per request; the limit on tokens per request is reached earlier. */
        private int embeddingBatchSize = 100;

        public String getApiKey() { return apiKey; }
        public void setApiKey(String apiKey) { this.apiKey = apiKey; }
        public String getBaseUrl() { return baseUrl; }
        public void setBaseUrl(String baseUrl) { this.baseUrl = baseUrl; }
        public String getChatModel() { return chatModel; }
        public void setChatModel(String chatModel) { this.chatModel = chatModel; }
        public String getReasoningEffort() { return reasoningEffort; }
        public void setReasoningEffort(String reasoningEffort) { this.reasoningEffort = reasoningEffort; }
        public String getEmbeddingModel() { return embeddingModel; }
        public void setEmbeddingModel(String embeddingModel) { this.embeddingModel = embeddingModel; }
        public int getEmbeddingBatchSize() { return embeddingBatchSize; }
        public void setEmbeddingBatchSize(int embeddingBatchSize) { this.embeddingBatchSize = embeddingBatchSize; }
    }

    public static class DeepSeek {
        private String apiKey;
        private String baseUrl = "https://api.deepseek.com";
        private String chatModel = "deepseek-flash";

        public String getApiKey() { return apiKey; }
        public void setApiKey(String apiKey) { this.apiKey = apiKey; }
        public String getBaseUrl() { return baseUrl; }
        public void setBaseUrl(String baseUrl) { this.baseUrl = baseUrl; }
        public String getChatModel() { return chatModel; }
        public void setChatModel(String chatModel) { this.chatModel = chatModel; }
    }

    public ModelProvider getDefaultChatProvider() { return defaultChatProvider; }
    public void setDefaultChatProvider(ModelProvider defaultChatProvider) { this.defaultChatProvider = defaultChatProvider; }
    public Duration getTimeout() { return timeout; }
    public void setTimeout(Duration timeout) { this.timeout = timeout; }
    public int getMaxRetries() { return maxRetries; }
    public void setMaxRetries(int maxRetries) { this.maxRetries = maxRetries; }
    public int getMaxTokens() { return maxTokens; }
    public void setMaxTokens(int maxTokens) { this.maxTokens = maxTokens; }
    public Gateway getGateway() { return gateway; }
    public Qwen getQwen() { return qwen; }
    public Claude getClaude() { return claude; }
    public OpenAi getOpenai() { return openai; }
    public DeepSeek getDeepseek() { return deepseek; }
}
