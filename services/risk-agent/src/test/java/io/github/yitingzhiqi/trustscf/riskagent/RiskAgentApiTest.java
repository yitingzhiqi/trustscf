package io.github.yitingzhiqi.trustscf.riskagent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import io.github.yitingzhiqi.trustscf.riskagent.FakeHttp.Reply;
import io.github.yitingzhiqi.trustscf.riskagent.audit.AuditRun;
import io.github.yitingzhiqi.trustscf.riskagent.review.InMemoryProposalStore;
import io.github.yitingzhiqi.trustscf.riskagent.review.ProposalStore;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.convention.TestBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * The whole service with the real common-ai tool loop and the real scf-core client, against a fake Qwen and a
 * fake scf-core: what the model is offered, what reaches scf-core (caller headers), what the caller gets back.
 */
@SpringBootTest(properties = NoDatabase.EXCLUDE)
@AutoConfigureMockMvc
@ExtendWith(OutputCaptureExtension.class)
class RiskAgentApiTest extends NoDatabase {

    @TestBean
    ProposalStore proposals;

    static ProposalStore proposals() {
        return new InMemoryProposalStore();
    }

    static final FakeHttp QWEN = new FakeHttp();
    static final FakeHttp SCF = new FakeHttp();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("trustscf.ai.qwen.base-url", () -> QWEN.url("/compatible-mode/v1"));
        registry.add("trustscf.ai.qwen.api-key", () -> "qwen-test-key");
        registry.add("trustscf.ai.max-retries", () -> "0");
        registry.add("trustscf.risk-agent.scf-core.base-url", () -> SCF.url(""));
        for (String service : new String[] {"reconcile", "ledger", "knowledge", "iot-ingest"}) {
            registry.add("trustscf.risk-agent." + service + ".base-url", () -> SCF.url(""));
        }
    }

    @AfterAll
    static void stop() {
        QWEN.close();
        SCF.close();
    }

    @Autowired
    MockMvc mvc;

    @BeforeEach
    void reset() {
        QWEN.reset();
        SCF.reset();
        clearInvocations(audit);
    }

    private static MockHttpServletRequestBuilder funder(MockHttpServletRequestBuilder request) {
        return request.header("X-Caller-Id", "FUNDER:bank-1").header("X-Caller-Roles", "FUNDER");
    }

    @Test
    void onlyAFunderMayRunTheAgentOrListItsTools() throws Exception {
        // The agent reads every party's records as RISK_AGENT; a buyer must not get around scf-core through it.
        mvc.perform(post("/api/risk-agent/runs").header("X-Caller-Id", "BUYER:001").header("X-Caller-Roles", "BUYER")
                        .contentType(MediaType.APPLICATION_JSON).content(question("订单 41 的详情？")))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/risk-agent/runs").contentType(MediaType.APPLICATION_JSON).content(question("x")))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/api/risk-agent/tools").header("X-Caller-Id", "SUPPLIER:001"))
                .andExpect(status().isForbidden());
        assertThat(QWEN.requests()).isEmpty();
    }

    private static String question(String q) {
        return "{\"question\":\"" + q + "\"}";
    }

    @Test
    void runCallsScfCoreAsTheRiskAgentAndReportsEveryStep(CapturedOutput output) throws Exception {
        QWEN.then(Reply.ok(FakeHttp.toolCall("call_1", "getReceivable", "{\"receivableId\":\"42\"}")))
                .then(Reply.ok(FakeHttp.chatAnswer("结论：应收 42 已确权，可以进入融资审批。")));
        SCF.then(Reply.ok(FakeHttp.RECEIVABLE_42));

        mvc.perform(funder(post("/api/risk-agent/runs")).header("Idempotency-Key", "audit-step").contentType(MediaType.APPLICATION_JSON)
                        .content(question("应收 42 能融资吗？")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.outcome").value("ANSWERED"))
                .andExpect(jsonPath("$.answer").value("结论：应收 42 已确权，可以进入融资审批。"))
                .andExpect(jsonPath("$.provider").value("QWEN"))
                .andExpect(jsonPath("$.modelTurns").value(2))
                .andExpect(jsonPath("$.inputTokens").value(180))
                .andExpect(jsonPath("$.steps.length()").value(1))
                .andExpect(jsonPath("$.steps[0].tool").value("getReceivable"))
                .andExpect(jsonPath("$.steps[0].arguments").value("{\"receivableId\":\"42\"}"))
                .andExpect(jsonPath("$.steps[0].failed").value(false))
                .andExpect(jsonPath("$.steps[0].resultSha256").value(org.hamcrest.Matchers.matchesPattern("[0-9a-f]{64}")))
                .andExpect(jsonPath("$.runId").isNotEmpty())
                .andExpect(jsonPath("$.summarySha256").isNotEmpty())
                .andExpect(jsonPath("$.steps[0].argumentsTruncated").value(false));

        FakeHttp.Recorded scf = SCF.requests().getFirst();
        assertThat(scf.method()).isEqualTo("GET");
        assertThat(scf.path()).isEqualTo("/api/scf/receivables/42");
        assertThat(scf.header("X-Caller-Id")).isEqualTo("risk-agent");
        assertThat(scf.header("X-Caller-Roles")).isEqualTo("RISK_AGENT");

        String firstTurn = QWEN.requests().get(0).body();
        assertThat(firstTurn).contains("\"name\":\"getReceivable\"").contains("融资风控助手");
        assertThat(QWEN.requests()).hasSize(2).allSatisfy(turn -> assertThat(turn.body())
                .containsPattern("\"temperature\":0(\\.0)?[,}]").contains("\"seed\":20261222"));
        String secondTurn = QWEN.requests().get(1).body();
        assertThat(secondTurn).contains("\"role\":\"tool\"").contains("AR-2026-0042");
        assertThat(output.getOut()).contains("risk agent run started runId=", "risk agent run completed runId=",
                "summarySha256=", "anchorStatus=PENDING")
                .doesNotContain("应收 42 能融资吗？", "结论：应收 42 已确权，可以进入融资审批。", "AR-2026-0042");
    }

    private static final String INVENTED = "应收 42 已确权，金额 123456 元，来自 getReceivable 的 amount 字段。";

    @Test
    void anInventedLookupIsSentBackOnceAndTheRealLookupIsReturned(CapturedOutput output) throws Exception {
        QWEN.then(Reply.ok(FakeHttp.chatAnswer(INVENTED)))
                .then(Reply.ok(FakeHttp.toolCall("call_1", "getReceivable", "{\"receivableId\":\"42\"}")))
                .then(Reply.ok(FakeHttp.chatAnswer("应收 42 金额 100000 元，来自 getReceivable 的 amount 字段。")));
        SCF.then(Reply.ok(FakeHttp.RECEIVABLE_42));

        mvc.perform(funder(post("/api/risk-agent/runs")).header("Idempotency-Key", "grounding-corrected")
                        .contentType(MediaType.APPLICATION_JSON).content(question("应收 42 的金额？")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.answer").value("应收 42 金额 100000 元，来自 getReceivable 的 amount 字段。"))
                .andExpect(jsonPath("$.modelTurns").value(3))
                .andExpect(jsonPath("$.steps.length()").value(1))
                .andExpect(jsonPath("$.steps[0].turn").value(2));

        assertThat(QWEN.requests().get(1).body()).contains(INVENTED).contains("没有成功查询到的数据");
        assertThat(output.getOut()).contains("risk agent answer not grounded").doesNotContain("123456");
    }

    @Test
    void anAnswerInventedTwiceIsWithheld(CapturedOutput output) throws Exception {
        QWEN.always(r -> Reply.ok(FakeHttp.chatAnswer(INVENTED)));

        mvc.perform(funder(post("/api/risk-agent/runs")).header("Idempotency-Key", "grounding-withheld")
                        .contentType(MediaType.APPLICATION_JSON).content(question("应收 42 的金额？")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.outcome").value("ANSWERED"))
                .andExpect(jsonPath("$.answer").value(containsString("已被系统拦截")))
                .andExpect(jsonPath("$.answer").value(org.hamcrest.Matchers.not(containsString("123456"))))
                .andExpect(jsonPath("$.steps").isEmpty());

        assertThat(QWEN.requests()).hasSize(2);
        assertThat(output.getOut()).contains("risk agent answer withheld").doesNotContain("123456");
    }

    @Test
    void scfCoreFailureReachesTheModelAsAShortErrorOnly() throws Exception {
        QWEN.then(Reply.ok(FakeHttp.toolCall("call_1", "getReceivable", "{\"receivableId\":\"99\"}")))
                .then(Reply.ok(FakeHttp.chatAnswer("查不到应收 99。")));
        SCF.then(new Reply(404, "{\"code\":\"COMMON.NOT_FOUND\",\"detail\":\"internal detail\"}"));

        mvc.perform(funder(post("/api/risk-agent/runs")).header("Idempotency-Key", "audit-scf-failure").contentType(MediaType.APPLICATION_JSON)
                        .content(question("应收 99 怎么样？")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.steps[0].failed").value(true));

        String secondTurn = QWEN.requests().get(1).body();
        assertThat(secondTurn).contains("ERROR: receivable 99 not found").doesNotContain("internal detail")
                .doesNotContain(SCF.url(""));
    }

    @Test
    void modelOutageIs503WithoutAnInventedAnswer() throws Exception {
        QWEN.always(r -> new Reply(503, "{\"error\":{\"message\":\"overloaded\"}}"));

        mvc.perform(funder(post("/api/risk-agent/runs")).header("Idempotency-Key", "audit-model-outage").contentType(MediaType.APPLICATION_JSON)
                        .content(question("应收 42 能融资吗？")))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("RISK_AGENT.MODEL_UNAVAILABLE"));
        verify(audit).fail(org.mockito.ArgumentMatchers.argThat(run -> run.status() == AuditRun.Status.RUNNING),
                eq("UNAVAILABLE"), any());
        verify(audit, never()).complete(any());
        assertThat(SCF.requests()).isEmpty();
    }

    @Test
    void requiresVisibleAsciiIdempotencyKeyBeforeCallingTheModel() throws Exception {
        mvc.perform(funder(post("/api/risk-agent/runs")).contentType(MediaType.APPLICATION_JSON).content(question("x")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("COMMON.IDEMPOTENCY_KEY_MISSING"));
        for (String key : new String[] {"", "a b", "中", "a".repeat(129)}) {
            mvc.perform(funder(post("/api/risk-agent/runs")).header("Idempotency-Key", key)
                            .contentType(MediaType.APPLICATION_JSON).content(question("x")))
                    .andExpect(status().isBadRequest());
        }
        assertThat(QWEN.requests()).isEmpty();
    }

    @Test
    void onlyTheOwningFunderCanReadOrVerifyARun() throws Exception {
        QWEN.then(Reply.ok(FakeHttp.chatAnswer("answer")));
        var response = mvc.perform(funder(post("/api/risk-agent/runs")).header("Idempotency-Key", "owner")
                        .contentType(MediaType.APPLICATION_JSON).content(question("x")))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        String runId = tools.jackson.databind.json.JsonMapper.builder().build().readTree(response).path("runId")
                .asString();
        String path = "/api/risk-agent/runs/" + runId;
        mvc.perform(funder(get(path))).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("COMPLETED"));
        for (String route : new String[] {path, path + "/verification"}) {
            mvc.perform(get(route).header("X-Caller-Id", "FUNDER:bank-1").header("X-Caller-Roles", "BUYER"))
                    .andExpect(status().isForbidden());
            mvc.perform(get(route).header("X-Caller-Id", "FUNDER:bank-2").header("X-Caller-Roles", "FUNDER"))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.code").value("RISK_AGENT.RUN_NOT_FOUND"));
        }
        assertThat(SCF.requests()).isEmpty();
    }

    @Test
    void blankOrHugeQuestionIsRejectedBeforeAnyModelCall() throws Exception {
        mvc.perform(funder(post("/api/risk-agent/runs")).header("Idempotency-Key", "audit-blank-question").contentType(MediaType.APPLICATION_JSON).content(question(" ")))
                .andExpect(status().isBadRequest());
        mvc.perform(funder(post("/api/risk-agent/runs")).header("Idempotency-Key", "audit-huge-question").contentType(MediaType.APPLICATION_JSON)
                        .content(question("问".repeat(2001))))
                .andExpect(status().isBadRequest());
        assertThat(QWEN.requests()).isEmpty();
    }

    @Test
    void toolsEndpointListsWhatTheModelIsOffered() throws Exception {
        mvc.perform(funder(get("/api/risk-agent/tools")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(10))
                .andExpect(jsonPath("$[*].name").value(org.hamcrest.Matchers.containsInAnyOrder("getReceivable",
                        "getOrder", "getGoodsReceipt", "getFinancing", "getBatchTemperature", "verifyBatchAnchors",
                        "getLatestReconciliation", "arbitrateDiscrepancy", "askPolicy", "compareWithLimit")))
                .andExpect(jsonPath("$[?(@.access != 'READ_ONLY')]").isEmpty())
                .andExpect(jsonPath("$[?(@.name == 'getReceivable')].description")
                        .value(org.hamcrest.Matchers.hasItem(containsString("应收"))));
    }
}
