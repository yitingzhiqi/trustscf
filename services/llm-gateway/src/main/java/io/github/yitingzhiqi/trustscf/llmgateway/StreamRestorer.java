package io.github.yitingzhiqi.trustscf.llmgateway;

import java.util.LinkedHashMap;
import java.util.Map;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Puts redacted values back into a streamed answer. A placeholder such as {@code [PHONE_1]} usually arrives in
 * pieces, so text that may be the beginning of one is held back until the next chunk decides.
 */
final class StreamRestorer {

    private static final String[] TEXT_FIELDS = {"content", "reasoning_content", "refusal"};

    /** Where a piece of text belongs; {@code tool} is -1 outside tool calls. */
    private record Place(int choice, String field, int tool) {
    }

    private final Map<String, String> originals;
    private final Map<Place, String> held = new LinkedHashMap<>();

    StreamRestorer(Map<String, String> originals) {
        this.originals = originals;
    }

    /** Rewrites the deltas of one chunk in place. */
    void restore(JsonNode choices) {
        if (originals.isEmpty()) {
            return;
        }
        for (JsonNode choice : choices) {
            int index = choice.path("index").asInt(0);
            JsonNode delta = choice.path("delta");
            for (String field : TEXT_FIELDS) {
                next(delta, field, new Place(index, field, -1));
            }
            next(delta.path("function_call"), "arguments", new Place(index, "function_call", -1));
            for (JsonNode call : delta.path("tool_calls")) {
                next(call.path("function"), "arguments",
                        new Place(index, "tool_calls", call.path("index").asInt(0)));
            }
            if (choice.hasNonNull("finish_reason") && choice instanceof ObjectNode object) {
                release(object, index);
            }
        }
    }

    private void next(JsonNode parent, String field, Place place) {
        if (!(parent instanceof ObjectNode object) || !object.path(field).isString()) {
            return;
        }
        String before = held.remove(place);
        String text = (before == null ? "" : before) + object.path(field).stringValue();
        for (var original : originals.entrySet()) {
            text = text.replace(original.getKey(), original.getValue());
        }
        int open = text.lastIndexOf('[');
        if (open >= 0) {
            String tail = text.substring(open);
            if (originals.keySet().stream().anyMatch(placeholder -> placeholder.startsWith(tail))) {
                held.put(place, tail);
                text = text.substring(0, open);
            }
        }
        object.put(field, text);
    }

    /** The answer ended on what looked like a placeholder: hand it over with the last chunk. */
    private void release(ObjectNode choice, int index) {
        held.entrySet().removeIf(entry -> {
            Place place = entry.getKey();
            if (place.choice() != index) {
                return false;
            }
            ObjectNode delta = choice.path("delta") instanceof ObjectNode given ? given : choice.putObject("delta");
            switch (place.field()) {
                case "function_call" -> append(objectIn(delta, "function_call"), "arguments", entry.getValue());
                case "tool_calls" -> append(objectIn(toolCall(delta, place.tool()), "function"), "arguments",
                        entry.getValue());
                default -> append(delta, place.field(), entry.getValue());
            }
            return true;
        });
    }

    private static ObjectNode toolCall(ObjectNode delta, int index) {
        for (JsonNode call : delta.path("tool_calls")) {
            if (call instanceof ObjectNode object && call.path("index").asInt(0) == index) {
                return object;
            }
        }
        var calls = delta.path("tool_calls").isArray() ? delta.withArray("tool_calls") : delta.putArray("tool_calls");
        return calls.addObject().put("index", index);
    }

    private static ObjectNode objectIn(ObjectNode parent, String field) {
        return parent.path(field) instanceof ObjectNode given ? given : parent.putObject(field);
    }

    private static void append(ObjectNode object, String field, String text) {
        object.put(field, object.path(field).asString("") + text);
    }
}
