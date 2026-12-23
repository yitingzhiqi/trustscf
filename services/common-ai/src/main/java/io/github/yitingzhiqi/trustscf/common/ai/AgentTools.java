package io.github.yitingzhiqi.trustscf.common.ai;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.metadata.ToolMetadata;

/**
 * A set of tools a model may call, usually built from objects whose methods carry Spring AI's {@code @Tool}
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

    /** Runs a tool that is described by a {@link ToolSpec} instead of an annotated method. */
    @FunctionalInterface
    public interface Invoker {

        /**
         * @param tool      the tool's name
         * @param arguments the JSON arguments exactly as the model sent them
         * @return what the model reads; throw {@link AgentToolException} to tell it why the call failed
         */
        String call(String tool, String arguments);
    }

    /**
     * Tools known only by their description, e.g. those an MCP server lists (T627). The specs reach the model
     * unchanged and every call goes to {@code invoker}.
     *
     * @throws IllegalArgumentException if two specs share a name
     */
    public static AgentTools fromSpecs(Collection<ToolSpec> specs, Invoker invoker) {
        Objects.requireNonNull(invoker, "invoker");
        Map<String, ToolCallback> byName = new TreeMap<>();
        for (ToolSpec spec : specs) {
            if (byName.putIfAbsent(spec.name(), new SpecCallback(spec, invoker)) != null) {
                throw new IllegalArgumentException("duplicate tool name: " + spec.name());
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

    /**
     * The same tools, each result passed through {@code filter} before the model reads it (T305). Filters
     * stack: the one added last runs last.
     */
    public AgentTools withResultFilter(ToolResultFilter filter) {
        Objects.requireNonNull(filter, "filter");
        Map<String, ToolCallback> filtered = new TreeMap<>();
        callbacks.forEach((name, callback) -> filtered.put(name, new FilteredCallback(callback, filter)));
        return new AgentTools(filtered);
    }

    boolean isEmpty() {
        return callbacks.isEmpty();
    }

    List<ToolCallback> callbacks() {
        return List.copyOf(callbacks.values());
    }

    private record SpecCallback(ToolSpec spec, Invoker invoker) implements ToolCallback {

        @Override
        public ToolDefinition getToolDefinition() {
            return ToolDefinition.builder().name(spec.name()).description(spec.description())
                    .inputSchema(spec.inputSchema()).build();
        }

        @Override
        public String call(String toolInput) {
            return invoker.call(spec.name(), toolInput);
        }
    }

    /** Delegates everything, then hands the result through the filter. */
    private record FilteredCallback(ToolCallback delegate, ToolResultFilter filter) implements ToolCallback {

        @Override
        public ToolDefinition getToolDefinition() {
            return delegate.getToolDefinition();
        }

        @Override
        public ToolMetadata getToolMetadata() {
            return delegate.getToolMetadata();
        }

        @Override
        public String call(String toolInput) {
            return apply(delegate.call(toolInput));
        }

        @Override
        public String call(String toolInput, ToolContext toolContext) {
            return apply(toolContext == null ? delegate.call(toolInput) : delegate.call(toolInput, toolContext));
        }

        private String apply(String result) {
            String out = filter.filter(delegate.getToolDefinition().name(), result == null ? "" : result);
            return out == null ? "" : out;
        }
    }
}
