package io.github.yitingzhiqi.trustscf.common.ai;

import io.micrometer.observation.ObservationRegistry;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.model.tool.ToolExecutionResult;
import org.springframework.ai.tool.ToolCallback;
import reactor.core.scheduler.Schedulers;

/**
 * One vendor's chat model behind the neutral types. The protocol differences (system prompt as a
 * message vs. a top-level field, {@code x-api-key} vs. bearer token, stop reason names) are handled by
 * the Spring AI model class; this class only converts types and normalises the finish reason.
 */
final class ChatBackend {

    /** Builds per-request options; each vendor has its own options class (all of them can carry tools). */
    interface OptionsFactory {
        ToolCallingChatOptions.Builder<?> create(int maxTokens, ChatRequest request);
    }

    /**
     * Executes the tool calls of one model answer. Spring AI 2.0 chat models only describe tools to the
     * vendor and parse the tool calls back; running them is up to the caller ("user-controlled tool
     * execution"). Limits are off because {@link ToolChatRequest#maxTurns()} bounds the run, and no
     * fallback resolution: only tools offered in this request can ever run. Each execution is one
     * observation with the tool's name; arguments and results are not part of it.
     */
    private final ToolCallingManager toolCalling;

    /** What Spring AI reports as finish reason on a chunk that does not finish the answer. */
    private static final String UNFINISHED = "_unknown";

    private final ModelProvider provider;
    private final ChatModel model;
    private final String modelName;
    private final OptionsFactory options;

    ChatBackend(ModelProvider provider, ChatModel model, String modelName, ObservationRegistry observations,
            OptionsFactory options) {
        this.provider = provider;
        this.model = model;
        this.modelName = modelName;
        this.options = options;
        this.toolCalling = ToolCallingManager.builder()
                .observationRegistry(observations)
                .unlimitedCallsPerTool()
                .unlimitedTotalToolCalls()
                .resolutionFallbackEnabled(false)
                .build();
    }

    ModelProvider provider() {
        return provider;
    }

    String modelName() {
        return modelName;
    }

    /** Returns text, model, finish reason and usage; latency is measured by the caller. */
    ChatResult call(ChatRequest request, int maxTokens) {
        ChatResponse response = model.call(new Prompt(toMessages(request),
                options.create(maxTokens, request).build()));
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

    /**
     * As {@link #call}, passing each piece of text on as it arrives, on the calling thread. Latency is measured by the
     * caller.
     *
     * <p>Two limits of the SDK's asynchronous client, which is the only one Spring AI streams with. When this method
     * is left early, the vendor connection may stay open until the call timeout. And the HTTP request is sent from
     * another thread, so it does not carry the caller's {@code traceparent} (ADR-0046).
     */
    ChatResult stream(ChatRequest request, int maxTokens, Consumer<String> onText) {
        Prompt prompt = new Prompt(toMessages(request), options.create(maxTokens, request).build());
        StringBuilder text = new StringBuilder();
        String reportedModel = null;
        String finishReason = null;
        int inputTokens = 0;
        int outputTokens = 0;
        // Closing the SDK's response waits for a read in progress, so a caller that gives up must not do it itself.
        try (Stream<ChatResponse> chunks = model.stream(prompt).cancelOn(Schedulers.boundedElastic()).toStream()) {
            for (ChatResponse chunk : (Iterable<ChatResponse>) chunks::iterator) {
                String m = chunk.getMetadata().getModel();
                reportedModel = m == null || m.isBlank() ? reportedModel : m;
                Usage usage = chunk.getMetadata().getUsage();
                if (usage != null) {
                    // Counts are totals so far, and zero on chunks that carry none.
                    inputTokens = Math.max(inputTokens, nonNull(usage.getPromptTokens()));
                    outputTokens = Math.max(outputTokens, nonNull(usage.getCompletionTokens()));
                }
                Generation generation = chunk.getResult();
                if (generation == null) {
                    continue;
                }
                String reason = generation.getMetadata().getFinishReason();
                if (reason != null && !reason.isBlank() && !UNFINISHED.equalsIgnoreCase(reason)) {
                    finishReason = reason;
                }
                String piece = generation.getOutput().getText();
                if (piece != null && !piece.isEmpty()) {
                    text.append(piece);
                    onText.accept(piece);
                }
            }
        }
        if (finishReason == null) {
            // The connection closed cleanly in mid-answer: the text so far must not pass for a whole one.
            throw new ModelClientException(ModelClientException.Kind.UNAVAILABLE, provider, 0,
                    "stream ended before the answer was finished", null);
        }
        if (text.toString().isBlank()) {
            throw invalid("response has no text");
        }
        return new ChatResult(text.toString(), provider, reportedModel == null ? modelName : reportedModel,
                normaliseFinishReason(finishReason), new TokenUsage(inputTokens, outputTokens), null);
    }

    /**
     * The tool loop: call the model; if it asks for tools, run them and call it again with the results;
     * stop when it answers without asking, or after {@code maxTurns} model calls. Latency is measured by
     * the caller.
     */
    ToolChatResult callWithTools(ToolChatRequest request, int maxTokens) {
        ToolStepRecorder recorder = new ToolStepRecorder();
        List<ToolCallback> tools = recorder.wrap(request.tools().callbacks());
        Set<String> offered = request.tools().names();
        ToolCallingChatOptions opts = options.create(maxTokens, request.chat())
                .toolCallbacks(tools)
                .build();
        List<Message> history = toMessages(request.chat());
        int inputTokens = 0;
        int outputTokens = 0;
        String reportedModel = null;
        for (int turn = 1; ; turn++) {
            Prompt prompt = new Prompt(history, opts);
            ChatResponse response = model.call(prompt);
            Generation generation = response == null ? null : response.getResult();
            if (generation == null) {
                throw invalid("response has no generation");
            }
            Usage usage = response.getMetadata().getUsage();
            if (usage != null) {
                inputTokens += nonNull(usage.getPromptTokens());
                outputTokens += nonNull(usage.getCompletionTokens());
            }
            String m = response.getMetadata().getModel();
            reportedModel = m == null || m.isBlank() ? modelName : m;
            AssistantMessage output = generation.getOutput();
            TokenUsage tokens = new TokenUsage(inputTokens, outputTokens);
            if (!output.hasToolCalls()) {
                String text = output.getText();
                if (text == null || text.isBlank()) {
                    throw invalid("response has neither text nor tool calls");
                }
                return new ToolChatResult(text, ToolChatResult.Outcome.ANSWERED, provider, reportedModel,
                        normaliseFinishReason(generation.getMetadata().getFinishReason()), turn, recorder.steps(),
                        tokens, null);
            }
            if (turn >= request.maxTurns()) {
                return new ToolChatResult(null, ToolChatResult.Outcome.TURN_LIMIT, provider, reportedModel,
                        "tool_calls", turn, recorder.steps(), tokens, null);
            }
            for (AssistantMessage.ToolCall call : output.getToolCalls()) {
                // Never run, or even look up, a tool that was not offered in this request.
                if (!offered.contains(call.name())) {
                    throw invalid("model called a tool that was not offered: " + call.name());
                }
            }
            ToolExecutionResult executed = toolCalling.executeToolCalls(prompt, response);
            recorder.finishTurn(turn, output);
            history = executed.conversationHistory();
        }
    }

    private static List<Message> toMessages(ChatRequest request) {
        List<Message> messages = new ArrayList<>();
        if (request.system() != null) {
            messages.add(new SystemMessage(request.system()));
        }
        for (ChatMessage m : request.messages()) {
            messages.add(m.role() == ChatMessage.Role.USER ? new UserMessage(m.text()) : new AssistantMessage(m.text()));
        }
        return messages;
    }

    private ModelClientException invalid(String message) {
        return new ModelClientException(ModelClientException.Kind.INVALID_RESPONSE, provider, 0, message, null);
    }

    /** OpenAI says {@code stop}/{@code length}; Anthropic says {@code end_turn}/{@code max_tokens}. */
    static String normaliseFinishReason(String raw) {
        if (raw == null) {
            return "unknown";
        }
        return switch (raw.toLowerCase(Locale.ROOT)) {
            case "stop", "end_turn", "stop_sequence" -> "stop";
            case "length", "max_tokens" -> "length";
            case "tool_calls", "tool_use" -> "tool_calls";
            default -> raw.toLowerCase(Locale.ROOT);
        };
    }

    private static int nonNull(Integer value) {
        return value == null ? 0 : value;
    }
}
