package io.github.yitingzhiqi.trustscf.mcp;

import io.github.yitingzhiqi.trustscf.common.ai.AgentToolException;
import io.github.yitingzhiqi.trustscf.common.ai.AgentTools;
import io.github.yitingzhiqi.trustscf.common.ai.ToolSpec;
import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpSchema.TextContent;
import java.net.http.HttpRequest;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * What an MCP client such as Claude Code does with a server: list the tools, show them to the model as they are,
 * and send each call the model makes back to the server. One instance per run and caller.
 */
final class McpTools implements AutoCloseable {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final McpSyncClient client;

    McpTools(int port, String caller, String role) {
        client = McpClient.sync(HttpClientStreamableHttpTransport.builder("http://127.0.0.1:" + port)
                .endpoint("/api/mcp").requestBuilder(HttpRequest.newBuilder()
                        .header(Caller.ID_HEADER, caller).header(Caller.ROLES_HEADER, role)).build()).build();
        client.initialize();
    }

    /** The server's own introduction, which clients put into the system prompt. */
    String instructions() {
        return client.getServerInstructions();
    }

    AgentTools tools() {
        List<ToolSpec> specs = client.listTools().tools().stream()
                .map(t -> new ToolSpec(t.name(), t.description(), JSON.writeValueAsString(t.inputSchema()))).toList();
        return AgentTools.fromSpecs(specs, this::call);
    }

    String call(String tool, String arguments) {
        Map<String, Object> parsed;
        try {
            parsed = JSON.readValue(arguments, new TypeReference<>() { });
        } catch (JacksonException e) {
            throw new AgentToolException("arguments are not a JSON object");
        }
        CallToolResult result = client.callTool(CallToolRequest.builder(tool).arguments(parsed).build());
        String text = result.content().stream().map(c -> c instanceof TextContent t ? t.text() : "")
                .collect(Collectors.joining("\n"));
        if (Boolean.TRUE.equals(result.isError())) {
            throw new AgentToolException(text);
        }
        return text;
    }

    @Override
    public void close() {
        client.close();
    }
}
