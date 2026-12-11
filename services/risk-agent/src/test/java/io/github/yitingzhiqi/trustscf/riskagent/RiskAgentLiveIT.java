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
import org.springframework.test.context.bean.override.convention.TestBean;
import io.github.yitingzhiqi.trustscf.riskagent.review.InMemoryProposalStore;
import io.github.yitingzhiqi.trustscf.riskagent.review.ProposalStore;

/**
 * The real model (Qwen by default) with a fake scf-core: does the model actually pick the tool, pass the
 * right id and answer from the result? Opt-in and costs a few cents:
 * {@code ./mvnw -pl services/risk-agent verify -Dit.test=RiskAgentLiveIT -Dtrustscf.ai.live=true}
 * with {@code TRUSTSCF_DASHSCOPE_API_KEY} set. {@code -Dtrustscf.risk-agent.provider=CLAUDE} tries another vendor.
 */
@SpringBootTest(properties = NoDatabase.EXCLUDE)
public class RiskAgentLiveIT extends NoDatabase {

    @TestBean
    ProposalStore proposals;

    static ProposalStore proposals() {
        return new InMemoryProposalStore();
    }

    static final FakeHttp SCF = new FakeHttp();

    @BeforeAll
    static void live() {
        assumeTrue(Boolean.getBoolean("trustscf.ai.live"), "live model calls are off (-Dtrustscf.ai.live=true)");
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("trustscf.risk-agent.scf-core.base-url", () -> SCF.url(""));
        for (String service : new String[] {"reconcile", "ledger", "knowledge", "iot-ingest"}) {
            registry.add("trustscf.risk-agent." + service + ".base-url", () -> SCF.url(""));
        }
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

        var run = runs.runQuestion("应收账款 42 现在是什么状态？金额多少？能不能申请融资？", "FUNDER:live", "live-question");
        var r = run.result();

        System.out.printf("live run: provider=%s model=%s outcome=%s turns=%d steps=%s tokens=%s latency=%dms%n"
                + "answer: %s%n", r.provider(), r.model(), r.outcome(), r.modelTurns(),
                run.steps().stream().map(s -> s.tool() + s.arguments()).toList(), r.inputTokens() + "/" + r.outputTokens(), r.latencyMs(),
                r.answer());
        assertThat(r.outcome()).isEqualTo(ToolChatResult.Outcome.ANSWERED);
        assertThat(run.steps()).anySatisfy(s -> {
            assertThat(s.tool()).isEqualTo("getReceivable");
            assertThat(s.arguments()).contains("42");
            assertThat(s.failed()).isFalse();
        });
        assertThat(r.answer()).contains("100");
    }

    /**
     * A financing decision that needs several services: the model should follow receivable, order (batch),
     * temperature, chain check, reconciliation and policy, and notice the cold-chain excursion.
     */
    @Test
    void modelChainsTheToolsForAFinancingReview() {
        SCF.always(RiskAgentLiveIT::financingReviewWorld);

        ToolChatResult r = runs.runFinancingReview("资金方要审批应收 42 下的融资 77，请评估风险并给出建议。",
                null, "FUNDER:live").result();

        System.out.printf("live chain: outcome=%s turns=%d steps=%s tokens=%s latency=%dms%nanswer: %s%n",
                r.outcome(), r.modelTurns(), r.steps().stream().map(s -> s.tool() + s.arguments()).toList(),
                r.usage(), r.latency().toMillis(), r.text());
        assertThat(r.outcome()).isEqualTo(ToolChatResult.Outcome.ANSWERED);
        assertThat(r.steps()).extracting(s -> s.tool()).contains("getFinancing", "getOrder", "getBatchTemperature");
        assertThat(r.text()).contains("超温");
    }

    /**
     * Receivable 42, financing 77 (REQUESTED, 80000), order 41 on batch BATCH-001 with one window of 9 excursion
     * readings, a clean reconciliation and a policy that asks for a 20% cut: the world of a financing review.
     */
    public static Reply financingReviewWorld(FakeHttp.Recorded r) {
        return switch (r.path()) {
            case "/api/scf/receivables/42" -> Reply.ok(FakeHttp.RECEIVABLE_42);
            case "/api/scf/receivables/42/financings/77" -> Reply.ok("""
                    {"id":"77","financingNo":"FIN-77","receivableId":"42","applicationRef":"APP-1","amount":80000.00,
                     "status":"REQUESTED","createdAt":"2026-12-04T00:00:00Z","updatedAt":"2026-12-04T00:00:00Z"}""");
            case "/api/scf/orders/41" -> Reply.ok("""
                    {"id":"41","orderNo":"PO-41","batchNo":"BATCH-001","buyerId":"BUYER:001","supplierId":"SUPPLIER:001",
                     "sku":"FRUIT-CHERRY","quantity":100,"unitPrice":1000.00,"currency":"CNY","paymentTermDays":90,
                     "status":"RECEIVED","shippedAt":"2026-12-01T00:00:00Z","createdAt":"2026-11-30T00:00:00Z"}""");
            case "/api/iot/batches/BATCH-001/windows" -> Reply.ok("""
                    {"batchId":"BATCH-001","truncated":false,"windows":[
                     {"windowStart":"2026-12-09T08:00:00Z","windowEnd":"2026-12-09T08:10:00Z",
                      "anchorKey":"IOT:dev:BATCH-001:20261209T0800Z","merkleRoot":"%1$s","readings":120,
                      "deviceCount":2,"temperatureMin":3.1,"temperatureMax":5.2,"temperatureAvg":4.0,
                      "excursionReadings":0,"anchorStatus":"SUCCEEDED"},
                     {"windowStart":"2026-12-09T08:10:00Z","windowEnd":"2026-12-09T08:20:00Z",
                      "anchorKey":"IOT:dev:BATCH-001:20261209T0810Z","merkleRoot":"%1$s","readings":120,
                      "deviceCount":2,"temperatureMin":6.8,"temperatureMax":10.4,"temperatureAvg":8.1,
                      "excursionReadings":9,"anchorStatus":"SUCCEEDED"}]}""".formatted("ab".repeat(32)));
            case "/api/reconcile/batches/BATCH-001/runs/latest" -> Reply.ok("""
                    {"runId":5,"batchNo":"BATCH-001","documentCount":4,"discrepancyCount":0,
                     "createdAt":"2026-12-05T00:00:00Z","discrepancies":[]}""");
            case "/api/knowledge/answer" -> Reply.ok("""
                    {"answered":true,"answer":"冷链批次单个窗口超温读数超过 3 条的，融资须降额 20% 并经风控复核 [1]。",
                     "refusalReason":null,"citations":[{"number":1,"docId":"POL-001","version":1,"title":"融资审批制度",
                     "section":"第五条","text":"冷链批次单个窗口超温读数超过 3 条的，融资须降额 20% 并经风控复核。",
                     "verification":"VERIFIED"}],"warnings":[]}""");
            default -> r.path().startsWith("/api/ledger/anchors/") ? Reply.ok("{\"status\":\"MATCH\"}")
                    : new Reply(404, "{}");
        };
    }
}
