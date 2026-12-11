package io.github.yitingzhiqi.trustscf.common.ai;

import java.util.Objects;

/**
 * A chat in which the model may call tools before it answers.
 *
 * @param chat     system prompt, question, provider, token limit and temperature, as for a plain chat
 *                 ({@code maxTokens} applies to each model turn)
 * @param tools    the tools the model may call; the caller has already applied its own allow-list
 * @param maxTurns upper bound on model calls in this run, the final answer included. When the model is
 *                 still asking for tools after this many turns, the run stops with
 *                 {@link ToolChatResult.Outcome#TURN_LIMIT}.
 */
public record ToolChatRequest(ChatRequest chat, AgentTools tools, int maxTurns) {

    /** Hard ceiling so a misconfigured caller cannot run up an unbounded bill. */
    public static final int MAX_TURNS_CEILING = 20;

    public ToolChatRequest {
        Objects.requireNonNull(chat, "chat");
        Objects.requireNonNull(tools, "tools");
        if (maxTurns < 1 || maxTurns > MAX_TURNS_CEILING) {
            throw new IllegalArgumentException("maxTurns must be within [1, " + MAX_TURNS_CEILING + "]");
        }
    }
}
