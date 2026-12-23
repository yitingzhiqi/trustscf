package io.github.yitingzhiqi.trustscf.mcp;

import io.modelcontextprotocol.spec.McpError;
import io.modelcontextprotocol.spec.McpSchema;

/**
 * A tool could not answer, with a message written for the client: no addresses, response bodies or stack traces.
 * It extends {@link McpError} only because that is the one exception Spring AI hands on unchanged; ToolCatalog
 * turns it into a tool result with {@code isError}, which the model can read and act on.
 */
class ToolFailure extends McpError {

    ToolFailure(String message) {
        super(new McpSchema.JSONRPCResponse.JSONRPCError(McpSchema.ErrorCodes.INTERNAL_ERROR, message, null));
    }
}
