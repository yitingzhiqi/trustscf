package io.github.yitingzhiqi.trustscf.common.ai;

import java.time.Duration;
import java.util.List;

/**
 * The outcome of a {@link ToolChatRequest}.
 *
 * @param text         the final answer; {@code null} when the run hit the turn limit without one
 * @param outcome      whether the model finished on its own
 * @param provider     the vendor that answered
 * @param model        the model id the vendor reported on the last turn
 * @param finishReason the last turn's normalised finish reason ({@code stop}, {@code length}, {@code tool_calls}, ...)
 * @param modelTurns   how many times the model was called
 * @param steps        every tool call, in execution order
 * @param usage        tokens summed over all turns
 * @param latency      wall-clock time of the whole run, tools included
 */
public record ToolChatResult(String text, Outcome outcome, ModelProvider provider, String model,
        String finishReason, int modelTurns, List<ToolStep> steps, TokenUsage usage, Duration latency) {

    public enum Outcome {
        /** The model stopped asking for tools and answered. */
        ANSWERED,
        /** The model was still asking for tools when {@link ToolChatRequest#maxTurns()} was reached. */
        TURN_LIMIT
    }

    public ToolChatResult {
        steps = List.copyOf(steps);
    }
}
