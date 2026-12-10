package io.github.yitingzhiqi.trustscf.common.ai;

import java.util.List;

/**
 * A provider-neutral chat request.
 *
 * @param provider    which vendor to call; {@code null} means the configured default
 * @param system      optional system prompt (Qwen sends it as a system message, Claude as the
 *                    top-level {@code system} field; callers do not care)
 * @param messages    the conversation, first message from the user, roles alternating
 * @param maxTokens   upper bound for the answer; {@code null} means the configured default
 * @param temperature sampling temperature in [0, 1]; {@code null} means the provider default
 */
public record ChatRequest(ModelProvider provider, String system, List<ChatMessage> messages,
        Integer maxTokens, Double temperature) {

    public ChatRequest {
        if (messages == null || messages.isEmpty()) {
            throw new IllegalArgumentException("messages must not be empty");
        }
        messages = List.copyOf(messages);
        if (messages.getFirst().role() != ChatMessage.Role.USER) {
            throw new IllegalArgumentException("the first message must come from the user");
        }
        for (int i = 1; i < messages.size(); i++) {
            if (messages.get(i).role() == messages.get(i - 1).role()) {
                throw new IllegalArgumentException("message roles must alternate (index " + i + ")");
            }
        }
        if (messages.getLast().role() != ChatMessage.Role.USER) {
            throw new IllegalArgumentException("the last message must come from the user");
        }
        if (maxTokens != null && maxTokens < 1) {
            throw new IllegalArgumentException("maxTokens must be positive");
        }
        if (temperature != null && (temperature < 0.0 || temperature > 1.0)) {
            throw new IllegalArgumentException("temperature must be within [0, 1]");
        }
        if (system != null && system.isBlank()) {
            system = null;
        }
    }

    /** A single user question with the default provider and settings. */
    public static ChatRequest of(String userText) {
        return new ChatRequest(null, null, List.of(ChatMessage.user(userText)), null, null);
    }

    /** A single user question with a system prompt. */
    public static ChatRequest of(String system, String userText) {
        return new ChatRequest(null, system, List.of(ChatMessage.user(userText)), null, null);
    }

    public ChatRequest withProvider(ModelProvider newProvider) {
        return new ChatRequest(newProvider, system, messages, maxTokens, temperature);
    }

    public ChatRequest withMaxTokens(Integer newMaxTokens) {
        return new ChatRequest(provider, system, messages, newMaxTokens, temperature);
    }

    public ChatRequest withTemperature(Double newTemperature) {
        return new ChatRequest(provider, system, messages, maxTokens, newTemperature);
    }
}
