package io.github.yitingzhiqi.trustscf.llmgateway;

import java.util.ArrayList;
import java.util.Set;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

final class OpenAiResponsesAdapter {

    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();
    private static final Set<String> REQUEST_FIELDS = Set.of(
            "model", "messages", "tools", "tool_choice", "parallel_tool_calls", "reasoning_effort",
            "max_completion_tokens", "max_tokens", "temperature", "top_p", "response_format",
            "user", "stream", "n", "store");

    private OpenAiResponsesAdapter() {
    }

    static ObjectNode toResponsesRequest(ObjectNode chatRequest) {
        for (String field : chatRequest.propertyNames()) {
            if (!REQUEST_FIELDS.contains(field)) {
                throw unsupported(field);
            }
        }
        if (chatRequest.has("n")) {
            JsonNode n = chatRequest.path("n");
            if (!n.isIntegralNumber() || !n.canConvertToInt() || n.intValue() != 1) {
                throw unsupported("n");
            }
        }
        if (chatRequest.has("stream") && !chatRequest.path("stream").equals(JSON.getNodeFactory().booleanNode(false))) {
            throw unsupported("stream");
        }

        ObjectNode responseRequest = JSON.createObjectNode().put("store", false);
        copyFields(chatRequest, responseRequest, "model", "parallel_tool_calls", "temperature", "top_p", "user");
        var input = responseRequest.putArray("input");
        if (chatRequest.has("messages")) {
            for (JsonNode message : array(chatRequest.path("messages"), "messages")) {
                addMessage(input, message);
            }
        }

        if (chatRequest.has("tools")) {
            var tools = responseRequest.putArray("tools");
            for (JsonNode tool : array(chatRequest.path("tools"), "tools")) {
                if (!"function".equals(tool.path("type").asString(""))) {
                    throw unsupported("tools.type");
                }
                ObjectNode function = tools.addObject().put("type", "function");
                JsonNode definition = tool.path("function");
                copyFields(definition, function, "name", "description", "parameters", "strict");
                if (!function.has("strict")) {
                    function.put("strict", false);
                }
            }
        }
        if (chatRequest.has("tool_choice")) {
            addToolChoice(responseRequest, chatRequest.path("tool_choice"));
        }
        copyField(chatRequest, "reasoning_effort", responseRequest, "reasoning", "effort");
        String tokenField = chatRequest.has("max_completion_tokens") ? "max_completion_tokens" : "max_tokens";
        copyField(chatRequest, tokenField, responseRequest, "max_output_tokens");
        if (chatRequest.has("response_format")) {
            addResponseFormat(responseRequest, chatRequest.path("response_format"));
        }
        return responseRequest;
    }

    private static void addMessage(ArrayNode input, JsonNode message) {
        String role = message.path("role").asString("");
        JsonNode content = message.path("content");
        switch (role) {
            case "system", "developer", "user" -> {
                var item = input.addObject().put("role", role);
                if (content.isString()) {
                    item.set("content", content);
                } else {
                    var parts = item.putArray("content");
                    for (JsonNode part : array(content, "messages.content")) {
                        parts.addObject().put("type", "input_text").set("text", partText(part));
                    }
                }
            }
            case "assistant" -> {
                if (message.hasNonNull("content")) {
                    String text = joinedText(content);
                    if (!text.isEmpty()) {
                        input.addObject().put("role", role).put("content", text);
                    }
                }
                if (message.hasNonNull("tool_calls")) {
                    for (JsonNode call : array(message.path("tool_calls"), "messages.tool_calls")) {
                        if (!"function".equals(call.path("type").asString(""))) {
                            throw unsupported("messages.tool_calls.type");
                        }
                        ObjectNode item = input.addObject().put("type", "function_call");
                        copyField(call, "id", item, "call_id");
                        copyFields(call.path("function"), item, "name", "arguments");
                    }
                }
            }
            case "tool" -> {
                ObjectNode item = input.addObject().put("type", "function_call_output")
                        .put("output", joinedText(content));
                copyField(message, "tool_call_id", item, "call_id");
            }
            default -> throw unsupported("messages.role");
        }
    }

    private static String joinedText(JsonNode content) {
        if (content.isString()) {
            return content.stringValue();
        }
        var text = new StringBuilder();
        for (JsonNode part : array(content, "messages.content")) {
            text.append(partText(part).stringValue());
        }
        return text.toString();
    }

    private static JsonNode partText(JsonNode part) {
        if (!"text".equals(part.path("type").asString(""))) {
            throw unsupported("messages.content.type");
        }
        if (!part.path("text").isString()) {
            throw unsupported("messages.content.text");
        }
        return part.path("text");
    }

    private static ArrayNode array(JsonNode value, String field) {
        if (value instanceof ArrayNode items) {
            return items;
        }
        throw unsupported(field);
    }

    private static void addToolChoice(ObjectNode request, JsonNode choice) {
        switch (choice.asString("")) {
            case "auto", "none", "required" -> request.set("tool_choice", choice);
            default -> {
                if (!"function".equals(choice.path("type").asString(""))) {
                    throw unsupported("tool_choice");
                }
                var function = request.putObject("tool_choice").put("type", "function");
                copyFields(choice.path("function"), function, "name");
            }
        }
    }

    private static void addResponseFormat(ObjectNode request, JsonNode format) {
        switch (format.path("type").asString("")) {
            case "text" -> { }
            case "json_object" -> request.putObject("text").putObject("format").put("type", "json_object");
            case "json_schema" -> {
                var schema = request.putObject("text").putObject("format").put("type", "json_schema");
                copyFields(format.path("json_schema"), schema, "name", "schema", "strict", "description");
            }
            default -> throw unsupported("response_format.type");
        }
    }

    static byte[] toChatCompletion(byte[] responsesBody) {
        JsonNode response;
        try {
            response = JSON.readTree(responsesBody);
        } catch (JacksonException error) {
            throw invalidResponse();
        }
        if (!response.isObject() || "failed".equals(response.path("status").asString(""))) {
            throw invalidResponse();
        }

        ObjectNode completion = JSON.createObjectNode().put("object", "chat.completion");
        copyFields(response, completion, "id", "model");
        copyField(response, "created_at", completion, "created");

        var assistant = JSON.createObjectNode().put("role", "assistant").putNull("content");
        var calls = JSON.createArrayNode();
        var text = new StringBuilder();
        var refusals = new ArrayList<String>();
        for (JsonNode item : response.path("output")) {
            switch (item.path("type").asString("")) {
                case "message" -> {
                    for (JsonNode part : item.path("content")) {
                        switch (part.path("type").asString("")) {
                            case "output_text" -> text.append(part.path("text").asString(""));
                            case "refusal" -> refusals.add(part.path("refusal").asString(""));
                            default -> { }
                        }
                    }
                }
                case "function_call" -> {
                    var call = calls.addObject().put("type", "function");
                    copyField(item, "call_id", call, "id");
                    copyFields(item, call.putObject("function"), "name", "arguments");
                }
                default -> { }
            }
        }
        if (!text.isEmpty()) {
            assistant.put("content", text.toString());
        }
        if (!refusals.isEmpty()) {
            assistant.put("refusal", String.join("", refusals));
        }
        if (!calls.isEmpty()) {
            assistant.set("tool_calls", calls);
        }
        var choice = completion.putArray("choices").addObject()
                .put("index", 0).put("finish_reason", finishReason(response, calls));
        choice.set("message", assistant);

        var usage = response.path("usage");
        var tokens = completion.putObject("usage");
        copyField(usage, "input_tokens", tokens, "prompt_tokens");
        copyField(usage, "output_tokens", tokens, "completion_tokens");
        copyFields(usage, tokens, "total_tokens");
        copyField(usage.path("input_tokens_details"), "cached_tokens",
                tokens, "prompt_tokens_details", "cached_tokens");
        copyField(usage.path("output_tokens_details"), "reasoning_tokens",
                tokens, "completion_tokens_details", "reasoning_tokens");
        return JSON.writeValueAsBytes(completion);
    }

    private static String finishReason(JsonNode response, ArrayNode calls) {
        if (!calls.isEmpty()) {
            return "tool_calls";
        }
        if ("incomplete".equals(response.path("status").asString(""))) {
            return switch (response.path("incomplete_details").path("reason").asString("")) {
                case "max_output_tokens" -> "length";
                case "content_filter" -> "content_filter";
                default -> "stop";
            };
        }
        return "stop";
    }

    private static void copyFields(JsonNode source, ObjectNode target, String... fields) {
        for (String field : fields) {
            copyField(source, field, target, field);
        }
    }

    private static void copyField(JsonNode source, String field, ObjectNode target, String name) {
        if (source.has(field)) {
            target.set(name, source.get(field));
        }
    }

    private static void copyField(JsonNode source, String field, ObjectNode target, String group, String name) {
        if (source.has(field)) {
            target.putObject(group).set(name, source.get(field));
        }
    }

    private static GatewayError unsupported(String field) {
        return GatewayError.invalid("unsupported_parameter",
                "Parameter '" + field + "' is not supported for the OpenAI Responses API");
    }

    private static GatewayError invalidResponse() {
        return new GatewayError(502, "server_error", "upstream_invalid_response", "Invalid OpenAI Responses API response");
    }
}
