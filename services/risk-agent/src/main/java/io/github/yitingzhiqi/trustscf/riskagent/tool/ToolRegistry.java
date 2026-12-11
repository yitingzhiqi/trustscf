package io.github.yitingzhiqi.trustscf.riskagent.tool;

import io.github.yitingzhiqi.trustscf.common.ai.AgentTools;
import io.github.yitingzhiqi.trustscf.common.ai.ToolSpec;
import io.github.yitingzhiqi.trustscf.riskagent.guard.PromptInjectionGuard;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.aop.support.AopUtils;
import org.springframework.util.ReflectionUtils;

/**
 * The tools the agent is offered, decided once at startup (ADR-0008):
 *
 * <ol>
 *   <li>every {@code @Tool} method of every {@link RiskTool} bean must declare a {@link ToolAccess} level;</li>
 *   <li>only the names in {@code trustscf.risk-agent.allowed-tools} are kept, and each must exist;</li>
 *   <li>a {@link AccessLevel#WRITE} tool is refused even when allow-listed: writes go through a person's
 *       confirmation instead (T303, {@code review.FinancingReviewService}).</li>
 * </ol>
 *
 * Any violation stops the service from starting, so a misconfiguration can never widen what the model may do.
 * Every tool's result then passes {@link PromptInjectionGuard} before the model reads it (T305).
 */
public final class ToolRegistry {

    private static final Logger log = LoggerFactory.getLogger(ToolRegistry.class);

    /** A tool as offered: what the model sees and its access level. */
    public record OfferedTool(String name, String description, AccessLevel access) {
    }

    private final AgentTools tools;
    private final List<OfferedTool> offered;

    public ToolRegistry(List<RiskTool> beans, List<String> allowed) {
        Map<String, AccessLevel> levels = new TreeMap<>();
        for (RiskTool bean : beans) {
            Class<?> type = AopUtils.getTargetClass(bean);
            for (Method method : ReflectionUtils.getUniqueDeclaredMethods(type)) {
                Tool tool = method.getAnnotation(Tool.class);
                if (tool == null) {
                    continue;
                }
                String name = tool.name().isEmpty() ? method.getName() : tool.name();
                ToolAccess access = method.getAnnotation(ToolAccess.class);
                if (access == null) {
                    throw new IllegalStateException("tool " + name + " in " + type.getName()
                            + " declares no @ToolAccess level (ADR-0008)");
                }
                levels.put(name, access.value());
            }
        }
        for (String name : allowed) {
            AccessLevel level = levels.get(name);
            if (level == AccessLevel.WRITE) {
                throw new IllegalStateException("tool " + name + " changes business state and cannot be offered to"
                        + " the model without human confirmation (ADR-0008, T303)");
            }
        }
        // Every result is screened before the model reads it (T305): not configurable, so it cannot be left out.
        this.tools = AgentTools.fromAnnotated(beans.toArray()).only(allowed)
                .withResultFilter(new PromptInjectionGuard());
        List<OfferedTool> list = new ArrayList<>();
        for (ToolSpec spec : tools.specs()) {
            list.add(new OfferedTool(spec.name(), spec.description(), levels.get(spec.name())));
        }
        this.offered = List.copyOf(list);
        log.info("risk agent tools offered={} declared={}", tools.names(), levels.keySet());
    }

    public AgentTools tools() {
        return tools;
    }

    public List<OfferedTool> offered() {
        return offered;
    }
}
