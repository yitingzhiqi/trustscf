package io.github.yitingzhiqi.trustscf.llmgateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

class OpenAiResponsesAdapterTest {

    @Test
    void mapsRequestOptionsAndPrefersMaxCompletionTokens() {
        assertThat(request("""
                {"model":"gpt-5.5","messages":[],"store":true,"stream":false,"n":1,
                 "parallel_tool_calls":false,"reasoning_effort":"medium","max_completion_tokens":256,"max_tokens":128,
                 "temperature":0.5,"top_p":0.75,"user":"fixture-user",
                 "tools":[{"type":"function","function":{"name":"lookup","description":"Fixture",
                   "parameters":{"type":"object"},"strict":true}},
                   {"type":"function","function":{"name":"second"}}],
                 "tool_choice":{"type":"function","function":{"name":"lookup"}}}
                """)).isEqualTo(json("""
                {"model":"gpt-5.5","input":[],"store":false,
                 "parallel_tool_calls":false,"reasoning":{"effort":"medium"},"max_output_tokens":256,
                 "temperature":0.5,"top_p":0.75,"user":"fixture-user",
                 "tools":[{"type":"function","name":"lookup","description":"Fixture",
                   "parameters":{"type":"object"},"strict":true},
                   {"type":"function","name":"second","strict":false}],
                 "tool_choice":{"type":"function","name":"lookup"}}
                """));
    }

    @ParameterizedTest
    @ValueSource(strings = {"auto", "none", "required"})
    void preservesNamedToolChoiceAndUsesLegacyTokenLimit(String toolChoice) {
        assertThat(request("""
                {"messages":[],"max_tokens":32,"tool_choice":"%s"}
                """.formatted(toolChoice))).isEqualTo(json("""
                {"input":[],"store":false,"max_output_tokens":32,"tool_choice":"%s"}
                """.formatted(toolChoice)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"true", "false", "null", "\"fixture\""})
    void alwaysDisablesStorage(String store) {
        assertThat(request("""
                {"messages":[],"store":%s}
                """.formatted(store))).isEqualTo(json("""
                {"input":[],"store":false}
                """));
    }

    @Test
    void replaysAssistantToolCallsAndResultsInMessageOrder() {
        ObjectNode request = (ObjectNode) json("""
                {"messages":[
                  {"role":"system","content":"S"},
                  {"role":"user","content":"U1"},
                  {"role":"assistant","content":[{"type":"text","text":"A"},{"type":"text","text":"1"}],
                    "tool_calls":[
                      {"id":"call_1","type":"function","function":{"name":"lookup","arguments":"{}"}},
                      {"id":"call_2","type":"function","function":{"name":"second","arguments":"[1]"}}]},
                  {"role":"tool","tool_call_id":"call_1","content":[{"type":"text","text":"R"},{"type":"text","text":"1"}]},
                  {"role":"tool","tool_call_id":"call_2","content":"R2"},
                  {"role":"user","content":"U2"}]}
                """);
        ObjectNode original = request.deepCopy();
        var input = OpenAiResponsesAdapter.toResponsesRequest(request).path("input");
        assertThat(input).isEqualTo(json("""
                [{"role":"system","content":"S"},{"role":"user","content":"U1"},
                 {"role":"assistant","content":"A1"},
                 {"type":"function_call","call_id":"call_1","name":"lookup","arguments":"{}"},
                 {"type":"function_call","call_id":"call_2","name":"second","arguments":"[1]"},
                 {"type":"function_call_output","call_id":"call_1","output":"R1"},
                 {"type":"function_call_output","call_id":"call_2","output":"R2"},
                 {"role":"user","content":"U2"}]
                """));
        assertThat(input.get(3).has("id")).isFalse();
        assertThat(input.get(4).has("id")).isFalse();
        assertThat(request).isEqualTo(original);
    }

    @ParameterizedTest
    @ValueSource(strings = {"system", "developer", "user"})
    void mapsInputTextPartsAndPreservesStringContent(String role) {
        assertThat(request("""
                {"messages":[{"role":"%s","content":[{"type":"text","text":"A"},{"type":"text","text":"B"}]},
                             {"role":"%s","content":"C"},{"role":"assistant","content":"D"},
                             {"role":"assistant","content":""},{"role":"assistant","content":null}]}
                """.formatted(role, role)).path("input")).isEqualTo(json("""
                [{"role":"%s","content":[{"type":"input_text","text":"A"},{"type":"input_text","text":"B"}]},
                 {"role":"%s","content":"C"},{"role":"assistant","content":"D"}]
                """.formatted(role, role)));
    }

    @Test
    void mapsResponseFormatsAndCopiesOnlySuppliedSchemaFields() {
        assertThat(request("""
                {"messages":[],"response_format":{"type":"text"}}
                """).has("text")).isFalse();
        assertThat(request("""
                {"messages":[],"response_format":{"type":"json_object"}}
                """).path("text")).isEqualTo(json("""
                {"format":{"type":"json_object"}}
                """));
        assertThat(request("""
                {"messages":[],"response_format":{"type":"json_schema","json_schema":{
                  "name":"fixture","schema":{"type":"object"},"strict":false,"description":"Fixture","extra":1}}}
                """).path("text")).isEqualTo(json("""
                {"format":{"type":"json_schema","name":"fixture","schema":{"type":"object"},
                  "strict":false,"description":"Fixture"}}
                """));
        assertThat(request("""
                {"messages":[],"response_format":{"type":"json_schema","json_schema":{
                  "name":"fixture","schema":{"type":"object"}}}}
                """).path("text")).isEqualTo(json("""
                {"format":{"type":"json_schema","name":"fixture","schema":{"type":"object"}}}
                """));
    }

    @Test
    void mapsTextAndUsageDetailsAndDiscardsReasoning() {
        assertThat(completion("""
                {"id":"resp_1","created_at":1765300000,"model":"gpt-5.5","status":"completed","output":[
                   {"type":"reasoning","id":"rs_1","summary":[]},
                   {"type":"message","content":[{"type":"output_text","text":"A"},{"type":"output_text","text":"B"}]},
                   {"type":"message","content":[{"type":"output_text","text":"C"}]}],
                 "usage":{"input_tokens":8,"output_tokens":5,"total_tokens":13,
                          "input_tokens_details":{"cached_tokens":4},"output_tokens_details":{"reasoning_tokens":2}}}
                """)).isEqualTo(json("""
                {"id":"resp_1","object":"chat.completion","created":1765300000,"model":"gpt-5.5",
                 "choices":[{"index":0,"message":{"role":"assistant","content":"ABC"},"finish_reason":"stop"}],
                 "usage":{"prompt_tokens":8,"completion_tokens":5,"total_tokens":13,
                          "prompt_tokens_details":{"cached_tokens":4},"completion_tokens_details":{"reasoning_tokens":2}}}
                """));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void mapsToolCallsWithOrWithoutText(boolean includeText) {
        String message = includeText ? """
                {"type":"message","content":[{"type":"output_text","text":"A"}]},
                """ : "";
        var choice = completion("""
                {"status":"incomplete","incomplete_details":{"reason":"max_output_tokens"},"output":[%s
                  {"type":"function_call","id":"fc_1","call_id":"call_1","name":"lookup","arguments":"{}"},
                  {"type":"function_call","id":"fc_2","call_id":"call_2","name":"second","arguments":"[]"}]}
                """.formatted(message)).path("choices").get(0);
        assertThat(choice.path("finish_reason").stringValue()).isEqualTo("tool_calls");
        assertThat(choice.path("message")).isEqualTo(json("""
                {"role":"assistant","content":%s,"tool_calls":[
                  {"id":"call_1","type":"function","function":{"name":"lookup","arguments":"{}"}},
                  {"id":"call_2","type":"function","function":{"name":"second","arguments":"[]"}}]}
                """.formatted(includeText ? "\"A\"" : "null")));
    }

    @Test
    void joinsRefusalPartsAndOmitsAbsentUsageDetails() {
        var result = completion("""
                {"output":[{"type":"message","content":[{"type":"refusal","refusal":"A"},
                    {"type":"refusal","refusal":"B"}]}],
                 "usage":{"input_tokens":1,"output_tokens":2,"total_tokens":3}}
                """);
        assertThat(result.path("choices").get(0)).isEqualTo(json("""
                {"index":0,"message":{"role":"assistant","content":null,"refusal":"AB"},"finish_reason":"stop"}
                """));
        assertThat(result.path("usage")).isEqualTo(json("""
                {"prompt_tokens":1,"completion_tokens":2,"total_tokens":3}
                """));
    }

    @ParameterizedTest
    @CsvSource({"max_output_tokens,length", "content_filter,content_filter", "unknown,stop"})
    void mapsIncompleteFinishReasons(String reason, String finishReason) {
        var choice = completion("""
                {"status":"incomplete","incomplete_details":{"reason":"%s"},"output":[]}
                """.formatted(reason)).path("choices").get(0);
        assertThat(choice.path("finish_reason").stringValue()).isEqualTo(finishReason);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "{", "[]", "null", "{} {}", "{\"status\":\"failed\"}"})
    void rejectsInvalidOrFailedResponses(String body) {
        GatewayError error = assertThrows(GatewayError.class, () -> completion(body));
        assertThat(error.status()).isEqualTo(502);
        assertThat(error.code()).isEqualTo("upstream_invalid_response");
    }

    private static JsonNode json(String body) {
        return FakeUpstream.JSON.readTree(body);
    }

    private static ObjectNode request(String body) {
        return OpenAiResponsesAdapter.toResponsesRequest((ObjectNode) json(body));
    }

    private static JsonNode completion(String body) {
        return FakeUpstream.JSON.readTree(OpenAiResponsesAdapter.toChatCompletion(body.getBytes(StandardCharsets.UTF_8)));
    }
}
