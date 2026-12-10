package io.github.yitingzhiqi.trustscf.common.ai;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;

/**
 * One vendor's chat model behind the neutral types. The protocol differences (system prompt as a
 * message vs. a top-level field, {@code x-api-key} vs. bearer token, stop reason names) are handled by
 * the Spring AI model class; this class only converts types and normalises the finish reason.
 */
final class ChatBackend {

    /** Builds per-request options; each vendor has its own options class. */
    interface OptionsFactory {
        ChatOptions create(int maxTokens, Double temperature);
    }

    private final ModelProvider provider;
    private final ChatModel model;
    private final String modelName;
    private final OptionsFactory options;

    ChatBackend(ModelProvider provider, ChatModel model, String modelName, OptionsFactory options) {
        this.provider = provider;
        this.model = model;
        this.modelName = modelName;
        this.options = options;
    }

    ModelProvider provider() {
        return provider;
    }

    String modelName() {
        return modelName;
    }

    /** Returns text, model, finish reason and usage; latency is measured by the caller. */
    ChatResult call(ChatRequest request, int maxTokens) {
        List<Message> messages = new ArrayList<>();
        if (request.system() != null) {
            messages.add(new SystemMessage(request.system()));
        }
        for (ChatMessage m : request.messages()) {
            messages.add(m.role() == ChatMessage.Role.USER ? new UserMessage(m.text()) : new AssistantMessage(m.text()));
        }
        ChatResponse response = model.call(new Prompt(messages, options.create(maxTokens, request.temperature())));
        Generation generation = response == null ? null : response.getResult();
        String text = generation == null ? null : generation.getOutput().getText();
        if (text == null || text.isBlank()) {
            throw new ModelClientException(ModelClientException.Kind.INVALID_RESPONSE, provider, 0,
                    "response has no text", null);
        }
        String reportedModel = response.getMetadata().getModel();
        Usage usage = response.getMetadata().getUsage();
        TokenUsage tokens = usage == null ? TokenUsage.NONE
                : new TokenUsage(nonNull(usage.getPromptTokens()), nonNull(usage.getCompletionTokens()));
        return new ChatResult(text, provider,
                reportedModel == null || reportedModel.isBlank() ? modelName : reportedModel,
                normaliseFinishReason(generation.getMetadata().getFinishReason()), tokens, null);
    }

    /** OpenAI says {@code stop}/{@code length}; Anthropic says {@code end_turn}/{@code max_tokens}. */
    static String normaliseFinishReason(String raw) {
        if (raw == null) {
            return "unknown";
        }
        return switch (raw.toLowerCase(Locale.ROOT)) {
            case "stop", "end_turn", "stop_sequence" -> "stop";
            case "length", "max_tokens" -> "length";
            default -> raw.toLowerCase(Locale.ROOT);
        };
    }

    private static int nonNull(Integer value) {
        return value == null ? 0 : value;
    }
}
