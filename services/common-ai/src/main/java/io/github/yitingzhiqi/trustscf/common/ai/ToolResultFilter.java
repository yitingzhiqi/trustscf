package io.github.yitingzhiqi.trustscf.common.ai;

/**
 * Rewrites what a tool returned before the model reads it, e.g. to strip hidden characters or to put a
 * warning around text that tries to instruct the model (T305). The rewritten text is also what
 * {@link ToolStep#result()} records, so the audit shows exactly what the model saw.
 *
 * <p>A filter that throws fails that tool call like any tool error: the model gets the generic internal
 * error text, never the unfiltered result.
 */
@FunctionalInterface
public interface ToolResultFilter {

    /**
     * @param tool   the tool's name
     * @param result the tool's serialized result (JSON for the annotated tools); never {@code null}
     * @return the text to hand to the model instead; {@code null} counts as empty
     */
    String filter(String tool, String result);
}
