package io.github.yitingzhiqi.trustscf.riskagent.learning;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.yitingzhiqi.trustscf.riskagent.FakeHttp;
import io.github.yitingzhiqi.trustscf.riskagent.FakeHttp.Reply;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** The hand-written loop puts the same conversation on the wire as the Spring AI one (RiskAgentApiTest). */
class HandRolledToolLoopTest {

    private FakeHttp qwen;

    @BeforeEach
    void setUp() {
        qwen = new FakeHttp();
    }

    @AfterEach
    void tearDown() {
        qwen.close();
    }

    private static final HandRolledToolLoop.Tool GET_RECEIVABLE = new HandRolledToolLoop.Tool("getReceivable",
            "按应收账款 id 查询一笔应收",
            """
            {"type":"object","properties":{"receivableId":{"type":"string","description":"应收账款 id"}},
             "required":["receivableId"]}""",
            args -> {
                if (!"42".equals(args.get("receivableId").asString())) {
                    throw new IllegalArgumentException("receivable not found");
                }
                return "{\"id\":\"42\",\"status\":\"CONFIRMED\"}";
            });

    @Test
    void toolThenAnswer() throws Exception {
        qwen.then(Reply.ok(FakeHttp.toolCall("call_1", "getReceivable", "{\"receivableId\":\"42\"}")))
                .then(Reply.ok(FakeHttp.chatAnswer("已确权。")));

        var outcome = new HandRolledToolLoop(qwen.url("/v1"), "k", "qwen-plus")
                .run("system", "应收 42？", List.of(GET_RECEIVABLE), 5);

        assertThat(outcome.answer()).isEqualTo("已确权。");
        assertThat(outcome.turns()).isEqualTo(2);
        assertThat(outcome.steps()).containsExactly(new HandRolledToolLoop.Step(1, "getReceivable",
                "{\"receivableId\":\"42\"}", "{\"id\":\"42\",\"status\":\"CONFIRMED\"}"));

        JsonNode second = JsonMapper.builder().build().readTree(qwen.requests().get(1).body()).get("messages");
        assertThat(second.size()).isEqualTo(4);
        assertThat(second.get(2).get("tool_calls").get(0).get("id").asString()).isEqualTo("call_1");
        assertThat(second.get(3).get("role").asString()).isEqualTo("tool");
        assertThat(second.get(3).get("tool_call_id").asString()).isEqualTo("call_1");
        assertThat(qwen.requests().get(0).header("Authorization")).isEqualTo("Bearer k");
    }

    @Test
    void toolErrorIsFedBackAndTurnLimitHolds() throws Exception {
        qwen.always(r -> Reply.ok(FakeHttp.toolCall("call_x", "getReceivable", "{\"receivableId\":\"7\"}")));

        var outcome = new HandRolledToolLoop(qwen.url("/v1"), "k", "qwen-plus")
                .run("system", "应收 7？", List.of(GET_RECEIVABLE), 3);

        assertThat(outcome.answer()).isNull();
        assertThat(outcome.steps()).hasSize(2).allSatisfy(s -> assertThat(s.result())
                .isEqualTo("ERROR: receivable not found"));
        assertThat(qwen.requests()).hasSize(3);
    }
}
