package io.github.yitingzhiqi.trustscf.common.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.yitingzhiqi.trustscf.common.ai.FakeProvider.Reply;
import io.github.yitingzhiqi.trustscf.common.ai.ModelClientException.Kind;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import tools.jackson.databind.JsonNode;

/**
 * The tool loop against local fake vendors: what goes on the wire (tool schemas, tool results), how many
 * model calls a run makes, and what happens when a tool fails or the model misbehaves.
 */
class ToolCallingTest {

    /** Tools as business code writes them: plain methods with Spring AI's annotations. */
    public static class ReceivableTools {
        final AtomicInteger calls = new AtomicInteger();

        @Tool(name = "getReceivable", description = "Looks up a receivable by id")
        public Map<String, Object> getReceivable(@ToolParam(description = "receivable id") long id) {
            calls.incrementAndGet();
            if (id == 7) {
                throw new AgentToolException("receivable 7 not found");
            }
            return Map.of("id", id, "status", "CONFIRMED", "amount", "100000.00");
        }

        @Tool(name = "broken", description = "Always fails with an internal error")
        public String broken() {
            calls.incrementAndGet();
            throw new IllegalStateException("jdbc:mysql://10.0.0.5 password=s3cret");
        }
    }

    public static class Duplicate {
        @Tool(name = "getReceivable", description = "Same name as another tool")
        public String getReceivable() {
            return "x";
        }
    }

    public static class DirectAnswer {
        @Tool(name = "direct", description = "Hands its result straight to the caller", returnDirect = true)
        public String direct() {
            return "x";
        }
    }

    private FakeProvider qwen;
    private FakeProvider claude;
    private ModelClient client;
    private ReceivableTools tools;

    @BeforeEach
    void setUp() {
        qwen = new FakeProvider();
        claude = new FakeProvider();
        ModelClientProperties props = new ModelClientProperties();
        props.getQwen().setBaseUrl(qwen.url("/compatible-mode/v1"));
        props.getClaude().setBaseUrl(claude.url(""));
        props.setMaxRetries(0);
        props.setTimeout(Duration.ofSeconds(5));
        client = ModelClients.create(props, "qwen-test-key", "claude-test-key");
        tools = new ReceivableTools();
    }

    @AfterEach
    void tearDown() {
        qwen.close();
        claude.close();
    }

    private ToolChatRequest request(int maxTurns) {
        return new ToolChatRequest(ChatRequest.of("You are a risk analyst.", "应收 42 能融资吗？"),
                AgentTools.fromAnnotated(tools), maxTurns);
    }

    @Test
    void qwenRunsToolThenAnswers() {
        qwen.then(Reply.ok(FakeProvider.openAiToolCalls(30, 10, new String[] {"getReceivable", "{\"id\":42}"})))
                .then(Reply.ok(FakeProvider.openAiChat("应收 42 已确权，可以融资。", "stop", 60, 20)));

        ToolChatResult r = client.chatWithTools(request(5));

        assertThat(r.outcome()).isEqualTo(ToolChatResult.Outcome.ANSWERED);
        assertThat(r.text()).isEqualTo("应收 42 已确权，可以融资。");
        assertThat(r.modelTurns()).isEqualTo(2);
        assertThat(r.usage()).isEqualTo(new TokenUsage(90, 30));
        assertThat(r.finishReason()).isEqualTo("stop");
        assertThat(r.latency()).isPositive();
        assertThat(r.steps()).hasSize(1);
        ToolStep step = r.steps().getFirst();
        assertThat(step.turn()).isEqualTo(1);
        assertThat(step.callId()).isEqualTo("call_1");
        assertThat(step.tool()).isEqualTo("getReceivable");
        assertThat(step.arguments()).isEqualTo("{\"id\":42}");
        assertThat(step.result()).contains("\"status\":\"CONFIRMED\"");
        assertThat(step.failed()).isFalse();

        List<FakeProvider.Recorded> sent = qwen.requests();
        assertThat(sent).hasSize(2);
        JsonNode offered = sent.get(0).body().get("tools");
        assertThat(offered.size()).isEqualTo(2);
        JsonNode fn = offered.get(1).get("function"); // sorted by name: broken, getReceivable
        assertThat(fn.get("name").asString()).isEqualTo("getReceivable");
        assertThat(fn.get("description").asString()).isEqualTo("Looks up a receivable by id");
        assertThat(fn.get("parameters").get("properties").get("id").get("description").asString())
                .isEqualTo("receivable id");

        // Second turn: the whole conversation, the assistant's tool call and the tool's answer.
        JsonNode messages = sent.get(1).body().get("messages");
        assertThat(messages.size()).isEqualTo(4);
        assertThat(messages.get(2).get("role").asString()).isEqualTo("assistant");
        assertThat(messages.get(2).get("tool_calls").get(0).get("id").asString()).isEqualTo("call_1");
        assertThat(messages.get(3).get("role").asString()).isEqualTo("tool");
        assertThat(messages.get(3).get("tool_call_id").asString()).isEqualTo("call_1");
        assertThat(messages.get(3).get("content").asString()).contains("CONFIRMED");
    }

    @Test
    void failingToolsDoNotEndTheRunAndLeakNothing() {
        qwen.then(Reply.ok(FakeProvider.openAiToolCalls(30, 10,
                        new String[] {"broken", "{}"}, new String[] {"getReceivable", "{\"id\":7}"})))
                .then(Reply.ok(FakeProvider.openAiChat("查不到应收 7。", "stop", 60, 20)));

        ToolChatResult r = client.chatWithTools(request(5));

        assertThat(r.outcome()).isEqualTo(ToolChatResult.Outcome.ANSWERED);
        assertThat(r.steps()).extracting(ToolStep::tool, ToolStep::callId, ToolStep::failed, ToolStep::result)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple("broken", "call_1", true, ToolStepRecorder.INTERNAL_ERROR),
                        org.assertj.core.groups.Tuple.tuple("getReceivable", "call_2", true,
                                "ERROR: receivable 7 not found"));
        String secondTurn = qwen.requests().get(1).body().toString();
        assertThat(secondTurn).contains("receivable 7 not found").doesNotContain("s3cret").doesNotContain("10.0.0.5");
    }

    @Test
    void resultFilterRewritesWhatTheModelAndTheStepSee() {
        qwen.then(Reply.ok(FakeProvider.openAiToolCalls(30, 10,
                        new String[] {"getReceivable", "{\"id\":42}"}, new String[] {"broken", "{}"})))
                .then(Reply.ok(FakeProvider.openAiChat("好的。", "stop", 60, 20)));
        AgentTools filtered = AgentTools.fromAnnotated(tools)
                .withResultFilter((tool, result) -> "{\"filtered\":\"" + tool + "\",\"chars\":" + result.length() + "}");

        ToolChatResult r = client.chatWithTools(new ToolChatRequest(ChatRequest.of("应收 42？"), filtered, 5));

        ToolStep get = r.steps().getFirst();
        assertThat(get.failed()).isFalse();
        assertThat(get.result()).startsWith("{\"filtered\":\"getReceivable\"").doesNotContain("CONFIRMED");
        // A tool that throws never reaches the filter: the model gets the usual error text.
        assertThat(r.steps().get(1).result()).isEqualTo(ToolStepRecorder.INTERNAL_ERROR);
        String secondTurn = qwen.requests().get(1).body().toString();
        assertThat(secondTurn).contains("filtered").doesNotContain("CONFIRMED");
        assertThat(filtered.names()).isEqualTo(AgentTools.fromAnnotated(tools).names());
    }

    @Test
    void aFilterThatThrowsFailsTheCallWithoutLeakingTheResult() {
        qwen.then(Reply.ok(FakeProvider.openAiToolCalls(30, 10, new String[] {"getReceivable", "{\"id\":42}"})))
                .then(Reply.ok(FakeProvider.openAiChat("查询失败。", "stop", 60, 20)));
        AgentTools filtered = AgentTools.fromAnnotated(tools).withResultFilter((tool, result) -> {
            throw new IllegalStateException("filter broke on " + result);
        });

        ToolChatResult r = client.chatWithTools(new ToolChatRequest(ChatRequest.of("应收 42？"), filtered, 5));

        assertThat(r.steps().getFirst().failed()).isTrue();
        assertThat(r.steps().getFirst().result()).isEqualTo(ToolStepRecorder.INTERNAL_ERROR);
        assertThat(qwen.requests().get(1).body().toString()).doesNotContain("CONFIRMED");
    }

    @Test
    void turnLimitStopsAModelThatKeepsAskingForTools() {
        qwen.always(Reply.ok(FakeProvider.openAiToolCalls(30, 10, new String[] {"getReceivable", "{\"id\":42}"})));

        ToolChatResult r = client.chatWithTools(request(2));

        assertThat(r.outcome()).isEqualTo(ToolChatResult.Outcome.TURN_LIMIT);
        assertThat(r.text()).isNull();
        assertThat(r.modelTurns()).isEqualTo(2);
        assertThat(r.finishReason()).isEqualTo("tool_calls");
        // The tools of the last turn are not run: nobody would read their results.
        assertThat(r.steps()).hasSize(1);
        assertThat(tools.calls).hasValue(1);
        assertThat(qwen.requests()).hasSize(2);
    }

    @Test
    void aToolThatWasNotOfferedIsNeverRun() {
        qwen.then(Reply.ok(FakeProvider.openAiToolCalls(30, 10, new String[] {"broken", "{}"})));
        ToolChatRequest onlyGet = new ToolChatRequest(ChatRequest.of("问题"),
                AgentTools.fromAnnotated(tools).only("getReceivable"), 5);

        assertThatThrownBy(() -> client.chatWithTools(onlyGet))
                .isInstanceOfSatisfying(ModelClientException.class, e -> {
                    assertThat(e.kind()).isEqualTo(Kind.INVALID_RESPONSE);
                    assertThat(e.getMessage()).contains("not offered: broken");
                });
        assertThat(tools.calls).hasValue(0);
        assertThat(qwen.requests().getFirst().body().get("tools").size()).isEqualTo(1);
    }

    @Test
    void claudeSpeaksToolUseProtocol() {
        claude.then(Reply.ok(FakeProvider.anthropicToolUse("toolu_1", "getReceivable", "{\"id\":42}", 40, 12)))
                .then(Reply.ok(FakeProvider.anthropicMessage("Confirmed receivable.", "end_turn", 70, 8)));

        ToolChatResult r = client.chatWithTools(new ToolChatRequest(
                ChatRequest.of("Be brief.", "Receivable 42?").withProvider(ModelProvider.CLAUDE),
                AgentTools.fromAnnotated(tools), 3));

        assertThat(r.text()).isEqualTo("Confirmed receivable.");
        assertThat(r.provider()).isEqualTo(ModelProvider.CLAUDE);
        assertThat(r.usage()).isEqualTo(new TokenUsage(110, 20));
        assertThat(r.steps()).singleElement().satisfies(s -> {
            assertThat(s.callId()).isEqualTo("toolu_1");
            assertThat(s.result()).contains("CONFIRMED");
        });
        JsonNode first = claude.requests().get(0).body();
        assertThat(first.get("tools").get(1).get("name").asString()).isEqualTo("getReceivable");
        assertThat(first.get("tools").get(1).get("input_schema").get("properties").has("id")).isTrue();
        JsonNode second = claude.requests().get(1).body().get("messages");
        JsonNode toolResult = second.get(second.size() - 1).get("content").get(0);
        assertThat(toolResult.get("type").asString()).isEqualTo("tool_result");
        assertThat(toolResult.get("tool_use_id").asString()).isEqualTo("toolu_1");
    }

    @Test
    void modelErrorsAreTranslatedAsForPlainChat() {
        qwen.always(Reply.status(401, "{\"error\":{\"message\":\"bad key\"}}"));

        assertThatThrownBy(() -> client.chatWithTools(request(3)))
                .isInstanceOfSatisfying(ModelClientException.class, e -> assertThat(e.kind()).isEqualTo(Kind.AUTH));
        assertThat(tools.calls).hasValue(0);
    }

    @Test
    void toolSetRejectsMistakesAtStartup() {
        assertThatThrownBy(() -> AgentTools.fromAnnotated(tools, new Duplicate()))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("duplicate tool name");
        assertThatThrownBy(() -> AgentTools.fromAnnotated(new Object()))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("No @Tool annotated methods");
        assertThatThrownBy(() -> AgentTools.fromAnnotated(new DirectAnswer()))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("returnDirect");
        assertThatThrownBy(() -> AgentTools.fromAnnotated(tools).only("getReceivabel"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("unknown tool");

        AgentTools set = AgentTools.fromAnnotated(tools);
        assertThat(set.names()).containsExactly("broken", "getReceivable");
        assertThat(set.specs()).extracting(ToolSpec::name).containsExactly("broken", "getReceivable");
    }

    @Test
    void toolsKnownOnlyByDescriptionGoToTheInvoker() {
        String schema = "{\"type\":\"object\",\"properties\":{\"orderId\":{\"type\":\"string\"}},"
                + "\"required\":[\"orderId\"]}";
        List<ToolSpec> specs = List.of(new ToolSpec("get_order", "按 id 查订单", schema));
        AgentTools remote = AgentTools.fromSpecs(specs, (tool, arguments) -> {
            if (arguments.contains("404")) {
                throw new AgentToolException("没有找到订单 404");
            }
            return tool + arguments;
        });
        assertThat(remote.specs()).isEqualTo(specs);
        qwen.then(Reply.ok(FakeProvider.openAiToolCalls(1, 1, new String[] {"get_order", "{\"orderId\":\"41\"}"},
                        new String[] {"get_order", "{\"orderId\":\"404\"}"})))
                .then(Reply.ok(FakeProvider.openAiChat("好", "stop", 1, 1)));

        ToolChatResult r = client.chatWithTools(new ToolChatRequest(ChatRequest.of("订单 41？"), remote, 3));

        assertThat(r.steps()).extracting(ToolStep::result)
                .containsExactly("get_order{\"orderId\":\"41\"}", "ERROR: 没有找到订单 404");
        assertThat(qwen.requests().getFirst().body().toString()).contains("按 id 查订单");
        assertThatThrownBy(() -> AgentTools.fromSpecs(List.of(specs.getFirst(), specs.getFirst()), (t, a) -> ""))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("duplicate tool name");
    }

    @Test
    void requestBoundsTurns() {
        assertThatThrownBy(() -> new ToolChatRequest(ChatRequest.of("q"), AgentTools.none(), 0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ToolChatRequest(ChatRequest.of("q"), AgentTools.none(), 21))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void digestIsShortAndStable() {
        assertThat(ToolStepRecorder.digest("abc")).isEqualTo("ba7816bf8f01cfea");
        assertThat(ToolStepRecorder.digest(null)).isEqualTo("-");
    }
}
