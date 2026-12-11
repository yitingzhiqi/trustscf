package io.github.yitingzhiqi.trustscf.common.ai;

import java.time.Duration;

/**
 * One tool call the model asked for and what came back, in the order they ran.
 *
 * @param turn      the model turn (1-based) whose answer requested this call
 * @param callId    the id the model gave the call (vendor-specific; may be {@code null})
 * @param tool      tool name
 * @param arguments the JSON arguments exactly as the model sent them
 * @param result    what the model was given back: the tool's JSON result, or an error text
 * @param failed    true when the tool threw; {@code result} then holds the error text the model saw
 * @param latency   time spent inside the tool
 */
public record ToolStep(int turn, String callId, String tool, String arguments, String result, boolean failed,
        Duration latency) {
}
