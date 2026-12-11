package io.github.yitingzhiqi.trustscf.riskagent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.yitingzhiqi.trustscf.common.ai.ToolChatResult;
import io.github.yitingzhiqi.trustscf.riskagent.FakeHttp.Reply;
import io.github.yitingzhiqi.trustscf.riskagent.run.AgentRunService;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * The real model (Qwen by default) with a fake scf-core: does the model actually pick the tool, pass the
 * right id and answer from the result? Opt-in and costs a few cents:
 * {@code ./mvnw -pl services/risk-agent verify -Dit.test=RiskAgentLiveIT -Dtrustscf.ai.live=true}
 * with {@code TRUSTSCF_DASHSCOPE_API_KEY} set. {@code -Dtrustscf.risk-agent.provider=CLAUDE} tries another vendor.
 */
@SpringBootTest
class RiskAgentLiveIT {

    static final FakeHttp SCF = new FakeHttp();

    @BeforeAll
    static void live() {
        assumeTrue(Boolean.getBoolean("trustscf.ai.live"), "live model calls are off (-Dtrustscf.ai.live=true)");
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("trustscf.risk-agent.scf-core.base-url", () -> SCF.url(""));
    }

    @AfterAll
    static void stop() {
        SCF.close();
    }

    @Autowired
    AgentRunService runs;

    @Test
    void modelLooksTheReceivableUpAndAnswersFromIt() {
        SCF.always(r -> r.path().equals("/api/scf/receivables/42") ? Reply.ok(FakeHttp.RECEIVABLE_42)
                : new Reply(404, "{}"));

        ToolChatResult r = runs.run("应收账款 42 现在是什么状态？金额多少？能不能申请融资？").result();

        System.out.printf("live run: provider=%s model=%s outcome=%s turns=%d steps=%s tokens=%s latency=%dms%n"
                + "answer: %s%n", r.provider(), r.model(), r.outcome(), r.modelTurns(),
                r.steps().stream().map(s -> s.tool() + s.arguments()).toList(), r.usage(), r.latency().toMillis(),
                r.text());
        assertThat(r.outcome()).isEqualTo(ToolChatResult.Outcome.ANSWERED);
        assertThat(r.steps()).anySatisfy(s -> {
            assertThat(s.tool()).isEqualTo("getReceivable");
            assertThat(s.arguments()).contains("42");
            assertThat(s.failed()).isFalse();
        });
        assertThat(r.text()).contains("100");
    }
}
