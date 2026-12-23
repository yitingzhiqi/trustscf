package io.github.yitingzhiqi.trustscf.llmgateway;

import java.util.Map;
import java.util.TreeMap;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/** Adds the chunks of a streamed chat answer up to the {@code chat.completion} they stand for. */
final class CompletionAssembler {

    private final ObjectNode head = JsonNodeFactory.instance.objectNode();
    private final Map<Integer, Choice> choices = new TreeMap<>();
    private JsonNode usage;
    private boolean lossless = true;

    private static final class Choice {
        private final ObjectNode message = JsonNodeFactory.instance.objectNode();
        private final Map<String, StringBuilder> texts = new TreeMap<>();
        private final Map<Integer, ObjectNode> calls = new TreeMap<>();
        private final Map<Integer, StringBuilder> arguments = new TreeMap<>();
        private JsonNode finishReason;
    }

    void add(ObjectNode chunk) {
        for (String field : new String[] {"id", "created", "model"}) {
            if (!head.has(field) && chunk.hasNonNull(field)) {
                head.set(field, chunk.get(field));
            }
        }
        // Usually the last chunk; where every chunk carries it, the latest total counts.
        if (chunk.path("usage").isObject()) {
            usage = chunk.get("usage");
        }
        for (JsonNode part : chunk.path("choices")) {
            Choice choice = choices.computeIfAbsent(part.path("index").asInt(0), index -> new Choice());
            if (part.hasNonNull("finish_reason")) {
                choice.finishReason = part.get("finish_reason");
            }
            lossless &= !part.hasNonNull("logprobs");
            for (var field : part.path("delta").properties()) {
                delta(choice, field.getKey(), field.getValue());
            }
        }
    }

    private void delta(Choice choice, String field, JsonNode value) {
        switch (field) {
            case "role" -> choice.message.set("role", value);
            case "content", "reasoning_content", "refusal" -> {
                if (value.isString()) {
                    choice.texts.computeIfAbsent(field, name -> new StringBuilder()).append(value.stringValue());
                }
            }
            case "tool_calls" -> value.forEach(call -> toolCall(choice, call));
            default -> lossless &= value.isNull();
        }
    }

    private static void toolCall(Choice choice, JsonNode part) {
        int index = part.path("index").asInt(0);
        ObjectNode call = choice.calls.computeIfAbsent(index, i -> JsonNodeFactory.instance.objectNode());
        for (String field : new String[] {"id", "type"}) {
            if (part.path(field).isString() && !part.path(field).stringValue().isEmpty()) {
                call.set(field, part.get(field));
            }
        }
        JsonNode function = part.path("function");
        if (function.path("name").isString() && !function.path("name").stringValue().isEmpty()) {
            call.withObject("function").set("name", function.get("name"));
        }
        choice.arguments.computeIfAbsent(index, i -> new StringBuilder())
                .append(function.path("arguments").asString(""));
    }

    /** Every choice said why it ended; otherwise the stream broke off. */
    boolean finished() {
        return !choices.isEmpty() && choices.values().stream().allMatch(choice -> choice.finishReason != null);
    }

    boolean lossless() {
        return lossless;
    }

    ObjectNode completion() {
        ObjectNode completion = head.deepCopy().put("object", "chat.completion");
        var list = completion.putArray("choices");
        choices.forEach((index, choice) -> {
            ObjectNode message = choice.message;
            if (!message.has("role")) {
                message.put("role", "assistant");
            }
            message.putNull("content");
            choice.texts.forEach((field, text) -> message.put(field, text.toString()));
            if (!choice.calls.isEmpty()) {
                var calls = message.putArray("tool_calls");
                choice.calls.forEach((position, call) -> {
                    call.withObject("function").put("arguments", choice.arguments.get(position).toString());
                    calls.add(call);
                });
            }
            var entry = list.addObject().put("index", index);
            entry.set("message", message);
            entry.set("finish_reason", choice.finishReason);
        });
        if (usage != null) {
            completion.set("usage", usage);
        }
        return completion;
    }
}
