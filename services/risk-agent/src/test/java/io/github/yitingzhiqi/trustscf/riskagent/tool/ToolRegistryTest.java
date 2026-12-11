package io.github.yitingzhiqi.trustscf.riskagent.tool;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.ai.tool.annotation.Tool;

/** The allow-list and access levels are enforced at startup (ADR-0008). */
class ToolRegistryTest {

    static class Mixed implements RiskTool {
        @Tool(name = "readA", description = "reads A")
        @ToolAccess(AccessLevel.READ_ONLY)
        public String readA() {
            return "a";
        }

        @Tool(name = "readB", description = "reads B")
        @ToolAccess(AccessLevel.READ_ONLY)
        public String readB() {
            return "b";
        }

        @Tool(name = "approveFinancing", description = "approves a financing")
        @ToolAccess(AccessLevel.WRITE)
        public String approveFinancing() {
            return "approved";
        }
    }

    static class Undeclared implements RiskTool {
        @Tool(name = "mystery", description = "no declared level")
        public String mystery() {
            return "?";
        }
    }

    @Test
    void onlyAllowListedReadToolsAreOffered() {
        ToolRegistry registry = new ToolRegistry(List.of(new Mixed()), List.of("readB"));

        assertThat(registry.tools().names()).containsExactly("readB");
        assertThat(registry.offered()).singleElement().satisfies(t -> {
            assertThat(t.name()).isEqualTo("readB");
            assertThat(t.access()).isEqualTo(AccessLevel.READ_ONLY);
        });
    }

    @Test
    void writeToolCannotBeAllowListed() {
        assertThatThrownBy(() -> new ToolRegistry(List.of(new Mixed()), List.of("readA", "approveFinancing")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("approveFinancing").hasMessageContaining("human confirmation");
    }

    @Test
    void toolWithoutDeclaredLevelStopsStartup() {
        assertThatThrownBy(() -> new ToolRegistry(List.of(new Mixed(), new Undeclared()), List.of("readA")))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("mystery")
                .hasMessageContaining("@ToolAccess");
    }

    @Test
    void misspelledAllowListEntryStopsStartup() {
        assertThatThrownBy(() -> new ToolRegistry(List.of(new Mixed()), List.of("readC")))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("unknown tool: readC");
    }

    @Test
    void emptyAllowListOffersNothing() {
        assertThat(new ToolRegistry(List.of(new Mixed()), List.of()).tools().names()).isEmpty();
    }
}
