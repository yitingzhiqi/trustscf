package io.github.yitingzhiqi.trustscf.common.ai;

/**
 * What the model is told about one tool: its name, what it does and the JSON Schema of its input.
 * Generated from the {@code @Tool}/{@code @ToolParam} annotations by {@link AgentTools#fromAnnotated}.
 */
public record ToolSpec(String name, String description, String inputSchema) {
}
