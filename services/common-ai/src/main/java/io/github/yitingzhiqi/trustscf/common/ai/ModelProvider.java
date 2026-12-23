package io.github.yitingzhiqi.trustscf.common.ai;

/**
 * The model vendors TrustSCF can talk to. Business code only picks a provider when it has a reason
 * to (for example an LLM judge that must differ from the answering model); otherwise it uses the
 * configured default.
 */
public enum ModelProvider {
    /** Alibaba Cloud Model Studio (DashScope), OpenAI-compatible protocol. Chat and embeddings. */
    QWEN,
    /** Anthropic Messages API (native protocol). Chat only: Anthropic has no embedding model. */
    CLAUDE,
    /**
     * OpenAI Chat Completions, used as the evaluation judge (T207) so that answers from Qwen are not graded by
     * Qwen, and embeddings, the second vendor next to Qwen (ADR-0047). Reasoning models: no temperature, the token limit includes reasoning tokens.
     */
    OPENAI,
    /** DeepSeek Chat Completions (OpenAI-compatible protocol). Chat and tool calling only. */
    DEEPSEEK
}
