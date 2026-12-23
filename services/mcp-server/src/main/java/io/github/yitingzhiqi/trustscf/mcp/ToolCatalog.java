package io.github.yitingzhiqi.trustscf.mcp;

import io.modelcontextprotocol.server.McpStatelessServerFeatures.SyncToolSpecification;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpSchema.TextContent;
import io.modelcontextprotocol.spec.McpSchema.Tool;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiPredicate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.mcp.annotation.provider.tool.SyncStatelessMcpToolProvider;

/**
 * Turns the {@code @McpTool} methods into the server's tool list. Every call passes through here, so this is
 * where calls are logged and where unexpected errors are cut down to a fixed sentence: Spring AI would send the
 * exception messages to the client. A tool that does not declare itself read-only stops the service at startup.
 */
final class ToolCatalog {

    private static final Logger log = LoggerFactory.getLogger(ToolCatalog.class);
    static final String INTERNAL_ERROR = "工具执行失败（内部错误）";

    private ToolCatalog() {
    }

    static List<SyncToolSpecification> of(List<Object> toolObjects) {
        return new SyncStatelessMcpToolProvider(toolObjects).getToolSpecifications().stream()
                .map(ToolCatalog::guarded).toList();
    }

    private static SyncToolSpecification guarded(SyncToolSpecification spec) {
        var tool = withOptionalFields(spec.tool());
        if (tool.annotations() == null || !Boolean.TRUE.equals(tool.annotations().readOnlyHint())) {
            throw new IllegalStateException("MCP tool " + tool.name() + " is not declared read-only (ADR-0050)");
        }
        return SyncToolSpecification.builder().tool(tool).callHandler((context, request) -> {
            long start = System.nanoTime();
            String outcome = "OK";
            try {
                CallToolResult result = spec.callHandler().apply(context, request);
                if (Boolean.TRUE.equals(result.isError())) {
                    outcome = "ERROR";
                    // Spring AI turned an exception into this result; its message stays here.
                    log.error("MCP tool {} failed: {}", tool.name(), result.content().stream()
                            .map(c -> c instanceof TextContent text ? text.text() : "").toList());
                    return error(INTERNAL_ERROR);
                }
                return CallToolResult.builder().structuredContent(withoutNulls(result.structuredContent())).build();
            } catch (ToolFailure e) {
                outcome = "REFUSED";
                return error(e.getMessage());
            } catch (RuntimeException e) {
                outcome = "ERROR";
                log.error("MCP tool {} failed", tool.name(), e);
                return error(INTERNAL_ERROR);
            } finally {
                // Arguments and results may hold business data: names and timing only (AGENTS.md section 7).
                log.info("mcp tool={} caller={} outcome={} ms={}", tool.name(), Caller.from(context).id(), outcome,
                        (System.nanoTime() - start) / 1_000_000);
            }
        }).build();
    }

    /**
     * The generated output schema calls every field required and non-null, but an order that has not shipped has
     * no {@code shippedAt}. A result that breaks the schema is refused by the server and by clients, so fields
     * without a value are left out of the result and no field is announced as required.
     */
    private static Tool withOptionalFields(Tool tool) {
        return new Tool(tool.name(), tool.title(), tool.description(), tool.inputSchema(),
                asMap(withoutRequired(tool.outputSchema())), tool.annotations(), tool.meta(), tool.icons());
    }

    private static Object withoutRequired(Object schema) {
        return rebuild(schema, (key, value) -> !(key.equals("required") && value instanceof List<?>));
    }

    private static Object withoutNulls(Object value) {
        return rebuild(value, (key, field) -> field != null);
    }

    private static Object rebuild(Object node, BiPredicate<Object, Object> keep) {
        if (node instanceof Map<?, ?> map) {
            Map<Object, Object> copy = new LinkedHashMap<>();
            map.forEach((key, value) -> {
                if (keep.test(key, value)) {
                    copy.put(key, rebuild(value, keep));
                }
            });
            return copy;
        }
        return node instanceof List<?> list ? list.stream().map(item -> rebuild(item, keep)).toList() : node;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object schema) {
        return (Map<String, Object>) schema;
    }

    private static CallToolResult error(String message) {
        return CallToolResult.builder().addTextContent(message).isError(true).build();
    }
}
