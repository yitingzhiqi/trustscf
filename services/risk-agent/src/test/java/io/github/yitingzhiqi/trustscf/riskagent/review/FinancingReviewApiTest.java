package io.github.yitingzhiqi.trustscf.riskagent.review;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import io.github.yitingzhiqi.trustscf.riskagent.FakeHttp;
import io.github.yitingzhiqi.trustscf.riskagent.FakeHttp.Recorded;
import io.github.yitingzhiqi.trustscf.riskagent.FakeHttp.Reply;
import io.github.yitingzhiqi.trustscf.riskagent.NoDatabase;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.convention.TestBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import tools.jackson.databind.json.JsonMapper;

/**
 * T303 end to end inside the service: review → PENDING proposal → a funder's decision → scf-core's own
 * endpoint, against a fake Qwen and a fake scf-core. The MySQL store is replaced by its in-memory twin here;
 * {@code FinancingReviewIT} runs the same flow on MySQL.
 */
@SpringBootTest(properties = NoDatabase.EXCLUDE)
@AutoConfigureMockMvc
class FinancingReviewApiTest extends NoDatabase {

    static final FakeHttp QWEN = new FakeHttp();
    static final FakeHttp SCF = new FakeHttp();
    static final JsonMapper JSON = JsonMapper.builder().build();

    static final String FUNDER = "FUNDER:bank-1";
    static final Instant START = Instant.parse("2026-12-11T09:00:00Z");

    static String financing(String status, String amount, String updatedAt) {
        return """
                {"id":"7","financingNo":"FIN-7","receivableId":"42","applicationRef":"APP-1","amount":%s,
                 "status":"%s","createdAt":"2026-12-10T00:00:00Z","updatedAt":"%s"}"""
                .formatted(amount, status, updatedAt);
    }

    static final String REQUESTED = financing("REQUESTED", "98000.00", "2026-12-10T01:00:00Z");

    static final String APPROVE_ADVICE = """
            {"recommendation":"APPROVE","riskLevel":"LOW","summary":"融资金额在应收范围内，状态待审批。",
             "reasons":["申请金额 98000 未超过应收"],
             "evidence":[{"tool":"getFinancing","field":"amount","value":"98000"},
                         {"tool":"getFinancing","field":"status","value":"REQUESTED"}]}""";

    /** What scf-core answers to GET financing; the POSTs are scripted per test. */
    static volatile String current = REQUESTED;
    static volatile Reply decisionReply;

    @TestBean
    ProposalStore store;

    static ProposalStore store() {
        return new InMemoryProposalStore();
    }

    @TestBean
    Clock clock;

    static Clock clock() {
        return new MutableClock(START);
    }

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
        ((InMemoryProposalStore) store).clear();
        ((MutableClock) clock).set(START);
        current = REQUESTED;
        decisionReply = Reply.ok(financing("APPROVED", "98000.00", "2026-12-11T09:05:00Z"));
        SCF.always(r -> r.method().equals("GET") ? Reply.ok(current) : decisionReply);
    }

    void modelAdvises(String adviceJson) {
        QWEN.then(Reply.ok(FakeHttp.toolCall("c1", "getFinancing", "{\"receivableId\":\"42\",\"financingId\":\"7\"}")))
                .then(Reply.ok(FakeHttp.chatAnswer(adviceJson)));
    }

    static MockHttpServletRequestBuilder asFunder(MockHttpServletRequestBuilder request, String id) {
        return request.header("X-Caller-Id", id).header("X-Caller-Roles", "FUNDER");
    }

    ResultActions review(String key) throws Exception {
        return mvc.perform(asFunder(post("/api/risk-agent/financing-reviews"), FUNDER)
                .header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON)
                .content("{\"receivableId\":\"42\",\"financingId\":\"7\"}"));
    }

    String reviewed(String adviceJson) throws Exception {
        modelAdvises(adviceJson);
        String body = review("rv-" + System.nanoTime()).andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        return JSON.readTree(body).path("id").asString();
    }

    ResultActions decide(String id, String funder, String decision, String reason) throws Exception {
        String body = reason == null ? "{\"decision\":\"" + decision + "\"}"
                : "{\"decision\":\"" + decision + "\",\"reason\":\"" + reason + "\"}";
        return mvc.perform(asFunder(post("/api/risk-agent/proposals/" + id + "/decision"), funder)
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }

    List<Recorded> decisionPosts() {
        return SCF.requests().stream().filter(r -> r.method().equals("POST")).toList();
    }

    @Test
    void aReviewStoresAPendingProposalAndARepeatDoesNotRunTheAgentAgain() throws Exception {
        modelAdvises(APPROVE_ADVICE);

        String id = JSON.readTree(review("rv-1").andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("PENDING"))
                .andExpect(jsonPath("$.recommendation").value("APPROVE"))
                .andExpect(jsonPath("$.advice.evidence[0].verified").value(true))
                .andExpect(jsonPath("$.financingAtReview.status").value("REQUESTED"))
                .andExpect(jsonPath("$.expiresAt").value("2026-12-11T09:30:00Z"))
                .andReturn().getResponse().getContentAsString()).path("id").asString();

        // The agent read scf-core as itself, and was told to answer in the review format.
        assertThat(SCF.requests()).allSatisfy(r -> {
            assertThat(r.method()).isEqualTo("GET");
            assertThat(r.header("X-Caller-Roles")).isEqualTo("RISK_AGENT");
        });
        assertThat(QWEN.requests().getFirst().body()).contains("recommendation").contains("融资 7");

        int modelCalls = QWEN.requests().size();
        review("rv-1").andExpect(status().isOk()).andExpect(jsonPath("$.id").value(id));
        assertThat(QWEN.requests()).hasSize(modelCalls);
    }

    @Test
    void anIdempotencyKeyCannotBeReusedForAnotherFinancing() throws Exception {
        reviewedWithKey("rv-x");
        mvc.perform(asFunder(post("/api/risk-agent/financing-reviews"), FUNDER).header("Idempotency-Key", "rv-x")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"receivableId\":\"42\",\"financingId\":\"8\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("COMMON.DUPLICATE_REQUEST"));
    }

    private void reviewedWithKey(String key) throws Exception {
        modelAdvises(APPROVE_ADVICE);
        review(key).andExpect(status().isCreated());
    }

    @Test
    void onlyAFunderWithACallerIdAndAKeyMayAskForAReview() throws Exception {
        String body = "{\"receivableId\":\"42\",\"financingId\":\"7\"}";
        mvc.perform(post("/api/risk-agent/financing-reviews").header("X-Caller-Id", "SUPPLIER:001")
                        .header("X-Caller-Roles", "SUPPLIER,RISK_AGENT").header("Idempotency-Key", "k")
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/risk-agent/financing-reviews").header("X-Caller-Roles", "FUNDER")
                        .header("Idempotency-Key", "k").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isUnauthorized());
        mvc.perform(asFunder(post("/api/risk-agent/financing-reviews"), FUNDER)
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("COMMON.IDEMPOTENCY_KEY_MISSING"));
        mvc.perform(asFunder(post("/api/risk-agent/financing-reviews"), FUNDER).header("Idempotency-Key", "k")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"receivableId\":\"42 OR 1=1\",\"financingId\":\"7\"}"))
                .andExpect(status().isBadRequest());
        mvc.perform(get("/api/risk-agent/proposals/1").header("X-Caller-Id", "risk-agent")
                        .header("X-Caller-Roles", "RISK_AGENT"))
                .andExpect(status().isForbidden());
        assertThat(QWEN.requests()).isEmpty();
        assertThat(SCF.requests()).isEmpty();
    }

    @Test
    void aFinancingThatIsNotWaitingForApprovalIsNotReviewed() throws Exception {
        current = financing("APPROVED", "98000.00", "2026-12-10T01:00:00Z");

        review("rv-2").andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("RISK_AGENT.FINANCING_NOT_REVIEWABLE"));
        assertThat(QWEN.requests()).isEmpty();
    }

    @Test
    void aFunderConfirmsTheAdviceAndScfCoreApprovesAsThatFunder() throws Exception {
        String id = reviewed(APPROVE_ADVICE);

        decide(id, FUNDER, "APPROVE", null).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CONFIRMED"))
                .andExpect(jsonPath("$.decision").value("APPROVE"))
                .andExpect(jsonPath("$.decidedBy").value(FUNDER))
                .andExpect(jsonPath("$.overridesAdvice").value(false))
                .andExpect(jsonPath("$.financingStatusAfterDecision").value("APPROVED"));

        assertThat(decisionPosts()).singleElement().satisfies(r -> {
            assertThat(r.path()).isEqualTo("/api/scf/receivables/42/financings/7/approval");
            assertThat(r.header("X-Caller-Id")).isEqualTo(FUNDER);
            assertThat(r.header("X-Caller-Roles")).isEqualTo("FUNDER");
            assertThat(r.header("Idempotency-Key")).isEqualTo("risk-proposal-" + id);
        });

        // Same decision again: answered from the proposal, nothing sent. The other decision: refused.
        decide(id, FUNDER, "APPROVE", null).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("CONFIRMED"));
        decide(id, FUNDER, "REJECT", "改主意").andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("RISK_AGENT.PROPOSAL_DECIDED"));
        assertThat(decisionPosts()).hasSize(1);
    }

    @Test
    void overridingTheAdviceNeedsAReason() throws Exception {
        String id = reviewed(APPROVE_ADVICE);
        decisionReply = Reply.ok(financing("REJECTED", "98000.00", "2026-12-11T09:05:00Z"));

        decide(id, FUNDER, "REJECT", " ").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("RISK_AGENT.REASON_REQUIRED"));
        assertThat(decisionPosts()).isEmpty();

        decide(id, FUNDER, "REJECT", "买方近期有逾期记录").andExpect(status().isOk())
                .andExpect(jsonPath("$.overridesAdvice").value(true))
                .andExpect(jsonPath("$.decisionReason").value("买方近期有逾期记录"));
        assertThat(decisionPosts()).singleElement()
                .satisfies(r -> assertThat(r.path()).endsWith("/financings/7/rejection"));
    }

    @Test
    void manualReviewAdviceCanOnlyBeDecidedWithAReason() throws Exception {
        // The model cites a value no tool returned: the approval is downgraded to MANUAL_REVIEW.
        String id = reviewed(APPROVE_ADVICE.replace("\"value\":\"98000\"", "\"value\":\"50000\""));

        mvc.perform(asFunder(get("/api/risk-agent/proposals/" + id), FUNDER)).andExpect(status().isOk())
                .andExpect(jsonPath("$.recommendation").value("MANUAL_REVIEW"))
                .andExpect(jsonPath("$.advice.downgrade").value("UNVERIFIED_EVIDENCE"))
                .andExpect(jsonPath("$.advice.evidence[0].verified").value(false));
        decide(id, FUNDER, "APPROVE", null).andExpect(status().isBadRequest());
        decide(id, FUNDER, "APPROVE", "已电话核实").andExpect(status().isOk());
    }

    @Test
    void aFinancingThatChangedSinceTheReviewMakesTheProposalStale() throws Exception {
        String id = reviewed(APPROVE_ADVICE);
        current = financing("REQUESTED", "120000.00", "2026-12-11T09:10:00Z");

        decide(id, FUNDER, "APPROVE", null).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("RISK_AGENT.PROPOSAL_STALE"));
        assertThat(decisionPosts()).isEmpty();
        mvc.perform(asFunder(get("/api/risk-agent/proposals/" + id), FUNDER))
                .andExpect(jsonPath("$.status").value("STALE"));
    }

    @Test
    void aProposalExpires() throws Exception {
        String id = reviewed(APPROVE_ADVICE);
        ((MutableClock) clock).advance(Duration.ofMinutes(30));

        decide(id, FUNDER, "APPROVE", null).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("RISK_AGENT.PROPOSAL_EXPIRED"));
        assertThat(decisionPosts()).isEmpty();
    }

    @Test
    void aLostScfCoreAnswerIsRetriedWithTheSameKeyByTheSameFunderOnly() throws Exception {
        String id = reviewed(APPROVE_ADVICE);
        decisionReply = new Reply(503, "{}");

        decide(id, FUNDER, "APPROVE", null).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("RISK_AGENT.SCF_CORE_UNAVAILABLE"));
        decide(id, "FUNDER:bank-2", "APPROVE", null).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("RISK_AGENT.PROPOSAL_BUSY"));

        // scf-core did approve meanwhile; the retry must not be refused as stale.
        current = financing("APPROVED", "98000.00", "2026-12-11T09:05:00Z");
        decisionReply = Reply.ok(current);
        decide(id, FUNDER, "APPROVE", null).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("CONFIRMED"));

        assertThat(decisionPosts()).hasSize(2)
                .allSatisfy(r -> assertThat(r.header("Idempotency-Key")).isEqualTo("risk-proposal-" + id));
    }

    @Test
    void whenScfCoreRefusesTheFunderTheProposalStaysOpen() throws Exception {
        String id = reviewed(APPROVE_ADVICE);
        decisionReply = new Reply(403, "{}");

        decide(id, FUNDER, "APPROVE", null).andExpect(status().isForbidden());
        mvc.perform(asFunder(get("/api/risk-agent/proposals/" + id), FUNDER))
                .andExpect(jsonPath("$.status").value("PENDING"));
    }

    @Test
    void aConflictAtScfCoreMakesTheProposalStale() throws Exception {
        String id = reviewed(APPROVE_ADVICE);
        decisionReply = new Reply(409, "{}");

        decide(id, FUNDER, "APPROVE", null).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("RISK_AGENT.PROPOSAL_STALE"));
    }

    @Test
    void idsBeyondA64BitNumberAreTheCallersMistake() throws Exception {
        mvc.perform(asFunder(post("/api/risk-agent/financing-reviews"), FUNDER).header("Idempotency-Key", "k")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"receivableId\":\"9223372036854775808\",\"financingId\":\"7\"}"))
                .andExpect(status().isBadRequest());
        mvc.perform(asFunder(get("/api/risk-agent/proposals/9223372036854775808"), FUNDER))
                .andExpect(status().isNotFound());
        assertThat(QWEN.requests()).isEmpty();
    }

    @Test
    void anUnknownProposalIsNotFound() throws Exception {
        mvc.perform(asFunder(get("/api/risk-agent/proposals/999"), FUNDER)).andExpect(status().isNotFound());
        mvc.perform(asFunder(get("/api/risk-agent/proposals/abc"), FUNDER)).andExpect(status().isNotFound());
        decide("999", FUNDER, "APPROVE", null).andExpect(status().isNotFound());
    }
}
