package io.github.yitingzhiqi.trustscf.riskagent.tool;

/**
 * Marks a bean whose {@code @Tool} methods the agent may be offered. {@link ToolRegistry} collects all of
 * them, checks every method's {@link ToolAccess} and applies the allow-list.
 */
public interface RiskTool {
}
