package io.github.yitingzhiqi.trustscf.mcp;

import io.modelcontextprotocol.common.McpTransportContext;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Who is asking, as gateway-edge vouched for them (ADR-0010). mcp-server has no identity of its own: every
 * downstream request carries these two values unchanged, so a tool can read exactly what the same person could
 * read over the REST API.
 *
 * @param roles the {@code X-Caller-Roles} value as sent, or an empty string
 */
record Caller(String id, String roles) {

    static final String ID_HEADER = "X-Caller-Id";
    static final String ROLES_HEADER = "X-Caller-Roles";
    private static final String CONTEXT_KEY = "caller";

    /** Same alphabets as the gateway's {@code sub} and {@code roles}. */
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9:._-]{1,64}");
    private static final Pattern ROLES = Pattern.compile("[A-Z][A-Z0-9_]{0,31}(,[A-Z][A-Z0-9_]{0,31}){0,7}");

    static boolean isValid(String id, String roles) {
        return id != null && ID.matcher(id).matches()
                && (roles == null || roles.isEmpty() || ROLES.matcher(roles).matches());
    }

    McpTransportContext toContext() {
        return McpTransportContext.create(Map.of(CONTEXT_KEY, this));
    }

    static Caller from(McpTransportContext context) {
        if (context.get(CONTEXT_KEY) instanceof Caller caller) {
            return caller;
        }
        // CallerFilter lets nothing through without a caller; never fall back to an anonymous read.
        throw new IllegalStateException("no caller in the MCP context");
    }
}
