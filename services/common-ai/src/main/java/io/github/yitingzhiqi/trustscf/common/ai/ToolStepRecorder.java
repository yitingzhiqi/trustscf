package io.github.yitingzhiqi.trustscf.common.ai;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.metadata.ToolMetadata;

/**
 * Wraps each tool of one run so that every call is timed, recorded and logged, and so that a failing
 * tool never ends the run: the model gets a short error text instead and may try something else.
 *
 * <p>The log line carries tool name, latency, outcome and SHA-256 prefixes of arguments and result, never
 * the arguments or result themselves (they may hold business data; AGENTS.md section 7). The full values
 * stay in the returned {@link ToolStep}s, for the caller to audit (T304).
 *
 * <p>One instance per run; not thread-safe (Spring AI runs a turn's tool calls one after another).
 */
final class ToolStepRecorder {

    private static final Logger log = LoggerFactory.getLogger(ToolStepRecorder.class);

    static final String INTERNAL_ERROR = "ERROR: tool failed (internal error)";

    private record Pending(String tool, String arguments, String result, boolean failed, Duration latency) {
    }

    private final List<ToolStep> steps = new ArrayList<>();
    private final List<Pending> pending = new ArrayList<>();

    List<ToolCallback> wrap(List<ToolCallback> callbacks) {
        return callbacks.stream().map(this::wrap).toList();
    }

    private ToolCallback wrap(ToolCallback delegate) {
        return new ToolCallback() {
            @Override
            public ToolDefinition getToolDefinition() {
                return delegate.getToolDefinition();
            }

            @Override
            public ToolMetadata getToolMetadata() {
                return delegate.getToolMetadata();
            }

            @Override
            public String call(String toolInput) {
                return call(toolInput, null);
            }

            @Override
            public String call(String toolInput, ToolContext toolContext) {
                long start = System.nanoTime();
                String result;
                boolean failed = false;
                try {
                    result = toolContext == null ? delegate.call(toolInput) : delegate.call(toolInput, toolContext);
                    if (result == null) {
                        result = "";
                    }
                } catch (RuntimeException e) {
                    failed = true;
                    result = errorText(e);
                }
                pending.add(new Pending(delegate.getToolDefinition().name(), toolInput, result, failed,
                        Duration.ofNanos(System.nanoTime() - start)));
                return result;
            }
        };
    }

    /**
     * Turns the calls made since the last turn into {@link ToolStep}s. Spring AI executes the model's tool
     * calls in the order the model listed them, so the n-th recorded call belongs to the n-th requested one.
     */
    void finishTurn(int turn, AssistantMessage requested) {
        List<AssistantMessage.ToolCall> calls = requested.getToolCalls();
        for (int i = 0; i < pending.size(); i++) {
            Pending p = pending.get(i);
            String callId = i < calls.size() && p.tool().equals(calls.get(i).name()) ? calls.get(i).id() : null;
            ToolStep step = new ToolStep(turn, callId, p.tool(), p.arguments(), p.result(), p.failed(), p.latency());
            steps.add(step);
            log.info("model tool step turn={} tool={} latencyMs={} failed={} argsSha256={} resultSha256={} resultChars={}",
                    turn, step.tool(), step.latency().toMillis(), step.failed(), digest(step.arguments()),
                    digest(step.result()), step.result().length());
        }
        pending.clear();
    }

    List<ToolStep> steps() {
        return List.copyOf(steps);
    }

    /** Only an {@link AgentToolException} message is meant for the model; anything else may leak internals. */
    static String errorText(Throwable failure) {
        for (Throwable t = failure; t != null; t = t.getCause()) {
            if (t instanceof AgentToolException e && e.getMessage() != null && !e.getMessage().isBlank()) {
                return "ERROR: " + e.getMessage();
            }
        }
        return INTERNAL_ERROR;
    }

    /** First 16 hex digits of SHA-256: enough to match a log line to an audit record, too short to be data. */
    static String digest(String text) {
        if (text == null) {
            return "-";
        }
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash, 0, 8);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
