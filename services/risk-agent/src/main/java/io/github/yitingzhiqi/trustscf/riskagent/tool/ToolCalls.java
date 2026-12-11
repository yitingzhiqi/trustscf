package io.github.yitingzhiqi.trustscf.riskagent.tool;

import io.github.yitingzhiqi.trustscf.common.ai.AgentToolException;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

/**
 * Turns a downstream call into what the model may read (ADR-0008): the value, or an {@link AgentToolException}
 * with a short message it can act on. Addresses, response bodies and stack traces never reach the model.
 */
final class ToolCalls {

    /** scf-core and reconcile ids are 64-bit numbers; anything else is the model's mistake, not a lookup. */
    static final Pattern NUMERIC_ID = Pattern.compile("[1-9][0-9]{0,18}");

    private ToolCalls() {
    }

    /** A trimmed decimal id, or the model is told what shape it should have; nothing is sent either way. */
    static String numericId(String name, String value) {
        if (value == null || !NUMERIC_ID.matcher(value.trim()).matches()) {
            throw new AgentToolException(name + " must be a decimal number string");
        }
        return value.trim();
    }

    /**
     * @param service the callee, named in "try later"
     * @param subject what was asked for, e.g. {@code "receivable 42"}, named in "not found" and "may not read"
     */
    static <T> T call(String service, String subject, Supplier<T> call) {
        T value;
        try {
            value = call.get();
        } catch (RestClientResponseException e) {
            throw switch (e.getStatusCode().value()) {
                case 404 -> new AgentToolException(subject + " not found", e);
                case 401, 403 -> new AgentToolException("the risk agent may not read " + subject, e);
                default -> unavailable(service, e);
            };
        } catch (RestClientException e) {
            throw unavailable(service, e);
        }
        if (value == null) {
            throw unavailable(service, null);
        }
        return value;
    }

    static AgentToolException unavailable(String service, Throwable cause) {
        return new AgentToolException(service + " is temporarily unavailable; try later", cause);
    }
}
