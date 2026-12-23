package io.github.yitingzhiqi.trustscf.mcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;
import io.modelcontextprotocol.spec.McpSchema.TextContent;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.ai.mcp.annotation.McpTool;
import org.springframework.ai.mcp.annotation.McpTool.McpAnnotations;

class ToolCatalogTest {

    static class Undeclared {
        @McpTool(name = "approve", description = "x")
        public String approve() {
            return "done";
        }
    }

    static class Broken {
        @McpTool(name = "broken", description = "x", annotations = @McpAnnotations(readOnlyHint = true))
        public String broken() {
            throw new IllegalStateException("jdbc:mysql://secret-host");
        }
    }

    @Test
    void aToolThatIsNotDeclaredReadOnlyStopsTheService() {
        assertThatThrownBy(() -> ToolCatalog.of(List.of(new Undeclared()))).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("approve");
    }

    @Test
    void unexpectedErrorsAreNotShownToTheClient() {
        var tool = ToolCatalog.of(List.of(new Broken())).getFirst();
        var result = tool.callHandler().apply(new Caller("BUYER-0001", "BUYER").toContext(),
                CallToolRequest.builder("broken").arguments(Map.of()).build());
        assertThat(result.isError()).isTrue();
        assertThat(((TextContent) result.content().getFirst()).text()).isEqualTo(ToolCatalog.INTERNAL_ERROR);
    }

    @Test
    void aMissingBaseUrlStopsTheService() {
        var service = new McpProperties.Service(" ", Duration.ofSeconds(1), Duration.ofSeconds(1));
        assertThatThrownBy(() -> new Downstream("iot-ingest", service)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("TRUSTSCF_MCP_IOT_INGEST_BASE_URL");
    }
}
