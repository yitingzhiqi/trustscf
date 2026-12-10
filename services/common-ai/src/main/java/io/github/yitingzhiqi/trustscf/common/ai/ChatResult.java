package io.github.yitingzhiqi.trustscf.common.ai;

import java.time.Duration;

/**
 * The answer and what it cost.
 *
 * @param text         the answer text
 * @param provider     the vendor that answered
 * @param model        the model id the vendor reported (falls back to the requested one)
 * @param finishReason normalised: {@code stop}, {@code length}, or the vendor's own value
 * @param usage        token counts
 * @param latency      wall-clock time of the call, retries included
 */
public record ChatResult(String text, ModelProvider provider, String model, String finishReason,
        TokenUsage usage, Duration latency) {

    /** True when the answer was cut off by the token limit. */
    public boolean truncated() {
        return "length".equals(finishReason);
    }
}
