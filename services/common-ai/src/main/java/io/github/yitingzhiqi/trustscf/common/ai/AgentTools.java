package io.github.yitingzhiqi.trustscf.common.ai;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.ai.tool.ToolCallback;

/**
 * A set of tools a model may call, built from objects whose methods carry Spring AI's {@code @Tool}
 * annotation. Spring AI derives each tool's name, description and JSON Schema from the annotations
 * and invokes the method with the model's JSON arguments; callers only ever see {@link ToolSpec}.
 *
 * <p>The annotations are the one Spring AI type business code may use (ADR-0008, a narrow exception to
 * ADR-0014): conversion, invocation and the vendor protocols stay inside common-ai.
 *
 * <p>Tools are kept sorted by name, so the model sees them in the same order on every run whatever order
 * reflection returns the methods in.
 */
public final class AgentTools {

    private final Map<String, ToolCallback> callbacks;

    private AgentTools(Map<String, ToolCallback> callbacks) {
        this.callbacks = callbacks;
    }

    /**
     * Collects every {@code @Tool} method of the given objects.
     *
     * @throws IllegalArgumentException if an object has no tool method, two tools share a name, or a tool
     *                                  sets {@code returnDirect}
     */
    public static AgentTools fromAnnotated(Object... toolObjects) {
        Map<String, ToolCallback> byName = new TreeMap<>();
        for (Object toolObject : toolObjects) {
            ToolCallback[] found;
            try {
                // Throws IllegalArgumentException itself when the object has no @Tool method.
                found = ToolCallbacks.from(toolObject);
            } catch (IllegalStateException e) {
                // Spring AI rejects duplicate names within one object with IllegalStateException.
                throw new IllegalArgumentException(e.getMessage(), e);
            }
            for (ToolCallback callback : found) {
                String name = callback.getToolDefinition().name();
                if (callback.getToolMetadata().returnDirect()) {
                    // returnDirect hands the raw tool result to the caller as the answer, skipping the model
                    // and the step log's final turn; the agent never wants that.
                    throw new IllegalArgumentException("tool " + name + " must not set returnDirect");
                }
                if (byName.putIfAbsent(name, callback) != null) {
                    throw new IllegalArgumentException("duplicate tool name: " + name);
                }
            }
        }
        return new AgentTools(byName);
    }

    /** No tools at all: the model can only answer. */
    public static AgentTools none() {
        return new AgentTools(Map.of());
    }

    /** Tool names. */
    public Set<String> names() {
        return new TreeSet<>(callbacks.keySet());
    }

    public List<ToolSpec> specs() {
        List<ToolSpec> specs = new ArrayList<>();
        for (ToolCallback c : callbacks.values()) {
            var d = c.getToolDefinition();
            specs.add(new ToolSpec(d.name(), d.description(), d.inputSchema()));
        }
        return List.copyOf(specs);
    }

    /**
     * Keeps only the named tools, for an allow-list.
     *
     * @throws IllegalArgumentException if a name is not one of these tools (a typo in configuration
     *                                  must fail at startup, not silently drop a tool)
     */
    public AgentTools only(Collection<String> names) {
        Map<String, ToolCallback> kept = new TreeMap<>();
        for (String name : names) {
            ToolCallback c = callbacks.get(name);
            if (c == null) {
                throw new IllegalArgumentException("unknown tool: " + name + " (known: " + names() + ")");
            }
            kept.put(name, c);
        }
        return new AgentTools(kept);
    }

    /** As {@link #only(Collection)}. */
    public AgentTools only(String... names) {
        return only(Arrays.asList(names));
    }

    boolean isEmpty() {
        return callbacks.isEmpty();
    }

    List<ToolCallback> callbacks() {
        return List.copyOf(callbacks.values());
    }
}
