package io.github.yitingzhiqi.trustscf.common.ai;

import java.util.Objects;

/** One turn of a conversation. The system prompt is not a message; see {@link ChatRequest#system()}. */
public record ChatMessage(Role role, String text) {

    public enum Role { USER, ASSISTANT }

    public ChatMessage {
        Objects.requireNonNull(role, "role");
        if (text == null || text.isBlank()) {
            throw new IllegalArgumentException("message text must not be blank");
        }
    }

    public static ChatMessage user(String text) {
        return new ChatMessage(Role.USER, text);
    }

    public static ChatMessage assistant(String text) {
        return new ChatMessage(Role.ASSISTANT, text);
    }
}
