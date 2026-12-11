package io.github.yitingzhiqi.trustscf.common.ai;

/**
 * Thrown by a tool method when the call failed for a reason the model may see and react to (for
 * example "receivable 42 not found"). The message goes back to the model as the tool result, so it
 * must not contain internal addresses, credentials or stack details. Any other exception from a
 * tool reaches the model only as {@code "internal error"} (ADR-0008).
 */
public class AgentToolException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public AgentToolException(String message) {
        super(message);
    }

    public AgentToolException(String message, Throwable cause) {
        super(message, cause);
    }
}
