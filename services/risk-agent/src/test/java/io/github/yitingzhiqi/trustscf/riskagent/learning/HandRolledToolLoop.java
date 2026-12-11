package io.github.yitingzhiqi.trustscf.riskagent.learning;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * For learning only (not used by the service): the "model → tool → model" loop written by hand over the
 * OpenAI-compatible Chat Completions protocol that Qwen speaks. It does what Spring AI's model class and
 * {@code ToolCallingManager} do for the real agent, so the two can be read side by side (docs/tasks/T301.md).
 *
 * <p>What Spring AI adds on top: JSON Schema generated from {@code @Tool}/{@code @ToolParam}, argument
 * conversion to Java types, the Anthropic protocol (tool_use / tool_result blocks), retries and observations.
 */
final class HandRolledToolLoop {

    /** A tool: its JSON Schema is written by hand here, where Spring AI derives it from the method. */
    record Tool(String name, String description, String parametersSchema, Function<JsonNode, String> call) {
    }

    record Step(int turn, String tool, String arguments, String result) {
    }

    record Outcome(String answer, int turns, List<Step> steps) {
    }

    private final ObjectMapper json = JsonMapper.builder().build();
    private final HttpClient http = HttpClient.newHttpClient();
    private final String baseUrl;
    private final String apiKey;
    private final String model;

    HandRolledToolLoop(String baseUrl, String apiKey, String model) {
        this.baseUrl = baseUrl;
        this.apiKey = apiKey;
        this.model = model;
    }

    Outcome run(String system, String question, List<Tool> tools, int maxTurns) throws IOException, InterruptedException {
        // 1. The conversation so far. Every turn sends all of it again: the protocol is stateless.
        ArrayNode messages = json.createArrayNode();
        messages.addObject().put("role", "system").put("content", system);
        messages.addObject().put("role", "user").put("content", question);
        // 2. Tool descriptions: name, what it does, and the JSON Schema of its arguments.
        ArrayNode toolDefs = json.createArrayNode();
        for (Tool t : tools) {
            ObjectNode fn = toolDefs.addObject().put("type", "function").putObject("function");
            fn.put("name", t.name()).put("description", t.description());
            fn.set("parameters", json.readTree(t.parametersSchema()));
        }
        List<Step> steps = new ArrayList<>();
        for (int turn = 1; turn <= maxTurns; turn++) {
            ObjectNode body = json.createObjectNode().put("model", model).put("enable_thinking", false);
            body.set("messages", messages);
            body.set("tools", toolDefs);
            JsonNode message = post(body).at("/choices/0/message");
            JsonNode calls = message.get("tool_calls");
            // 3. No tool call: the model has answered, the loop ends.
            if (calls == null || calls.isEmpty()) {
                return new Outcome(message.get("content").asString(), turn, steps);
            }
            if (turn == maxTurns) {
                break; // still asking for tools, but out of turns: do not run what nobody will read
            }
            // 4. The assistant turn, tool_calls included, goes back verbatim: each tool result refers to its id.
            messages.add(message);
            for (JsonNode call : calls) {
                String name = call.at("/function/name").asString();
                String arguments = call.at("/function/arguments").asString(); // a JSON *string*, parse it
                String result = execute(tools, name, arguments);
                steps.add(new Step(turn, name, arguments, result));
                // 5. One "tool" message per call, linked by tool_call_id.
                messages.addObject().put("role", "tool").put("tool_call_id", call.get("id").asString())
                        .put("content", result);
            }
        }
        return new Outcome(null, maxTurns, steps);
    }

    private String execute(List<Tool> tools, String name, String arguments) {
        for (Tool t : tools) {
            if (t.name().equals(name)) {
                try {
                    return t.call().apply(json.readTree(arguments));
                } catch (RuntimeException e) {
                    return "ERROR: " + e.getMessage(); // the model may recover; the run goes on
                }
            }
        }
        // Never run anything that was not offered, whatever name the model makes up.
        throw new IllegalStateException("model called a tool that was not offered: " + name);
    }

    private JsonNode post(ObjectNode body) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl + "/chat/completions"))
                .header("Authorization", "Bearer " + apiKey)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)))
                .build();
        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            throw new IOException("model answered HTTP " + response.statusCode());
        }
        return json.readTree(response.body());
    }
}
