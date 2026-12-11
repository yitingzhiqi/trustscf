package io.github.yitingzhiqi.trustscf.riskagent.review;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import io.github.yitingzhiqi.trustscf.riskagent.FakeHttp;
import io.github.yitingzhiqi.trustscf.riskagent.FakeHttp.Reply;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.mysql.MySQLContainer;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.json.JsonMapper;

/**
 * T303 on real MySQL 8.4 (Flyway V1, {@link JdbcProposalStore}) with a fake Qwen and scf-core: the snapshot
 * survives the round trip through DATETIME(6) and DECIMAL, and two funders deciding at once send one decision.
 */
// Anchor dispatch is exercised separately by AgentAuditIT.
@SpringBootTest(properties = "trustscf.risk-agent.audit.anchor-interval=1h")
@AutoConfigureMockMvc
@Import(FinancingReviewIT.Containers.class)
class FinancingReviewIT {

    @TestConfiguration(proxyBeanMethods = false)
    static class Containers {

        @Bean
        @ServiceConnection
        MySQLContainer mysql() {
            return new MySQLContainer(DockerImageName.parse("mysql:8.4.13")).withDatabaseName("trustscf_risk_agent");
        }
    }

    static final FakeHttp QWEN = new FakeHttp();
    static final FakeHttp SCF = new FakeHttp();
    static final String FINANCING = """
            {"id":"7","financingNo":"FIN-7","receivableId":"42","applicationRef":"APP-1","amount":98000.50,
             "status":"REQUESTED","createdAt":"2026-12-10T00:00:00Z","updatedAt":"2026-12-10T01:02:03.123456Z"}""";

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

    @Autowired
    JdbcClient jdbc;

    @Autowired
    ProposalStore store;

    @BeforeEach
    void reset() {
        QWEN.reset();
        SCF.reset();
    }

    String review(String key) throws Exception {
        QWEN.then(Reply.ok(FakeHttp.toolCall("c1", "getFinancing", "{\"receivableId\":\"42\",\"financingId\":\"7\"}")))
                .then(Reply.ok(FakeHttp.chatAnswer("""
                        {"recommendation":"APPROVE","riskLevel":"LOW","summary":"金额与状态正常。","reasons":["待审批"],
                         "evidence":[{"tool":"getFinancing","field":"amount","value":"98000.5"}]}""")));
        String body = mvc.perform(post("/api/risk-agent/financing-reviews").header("X-Caller-Id", "FUNDER:bank-1")
                        .header("X-Caller-Roles", "FUNDER").header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"receivableId\":\"42\",\"financingId\":\"7\"}"))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        return JsonMapper.builder().build().readTree(body).path("id").asString();
    }

    @Test
    void reviewAndDecisionOnMysql() throws Exception {
        SCF.always(r -> r.method().equals("GET") ? Reply.ok(FINANCING)
                : Reply.ok(FINANCING.replace("REQUESTED", "APPROVED")));
        String id = review("it-1");

        var audited = jdbc.sql("""
                SELECT p.run_id, r.kind, r.requested_by, r.status, r.request_id
                FROM ra_proposal p JOIN ra_agent_run r ON r.run_id = p.run_id
                WHERE p.id = :id
                """).param("id", Long.parseLong(id)).query().singleRow();
        assertThat(audited).containsEntry("kind", "FINANCING_REVIEW").containsEntry("requested_by", "FUNDER:bank-1")
                .containsEntry("status", "COMPLETED").containsEntry("request_id", null);
        mvc.perform(get("/api/risk-agent/runs/" + audited.get("run_id")).header("X-Caller-Id", "FUNDER:bank-1")
                        .header("X-Caller-Roles", "FUNDER"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("COMPLETED"))
                .andExpect(jsonPath("$.steps[0].tool").value("getFinancing"));

        // Snapshot read back from DATETIME(6) / DECIMAL(19,4) must still match scf-core, or every decision is stale.
        mvc.perform(post("/api/risk-agent/proposals/" + id + "/decision").header("X-Caller-Id", "FUNDER:bank-1")
                        .header("X-Caller-Roles", "FUNDER").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"decision\":\"APPROVE\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CONFIRMED"))
                .andExpect(jsonPath("$.financingStatusAfterDecision").value("APPROVED"));

        var row = jdbc.sql("SELECT status, decision, decided_by, recommendation FROM ra_proposal WHERE id = :id")
                .param("id", Long.parseLong(id)).query().singleRow();
        assertThat(row).containsEntry("status", "CONFIRMED").containsEntry("decision", "APPROVE")
                .containsEntry("decided_by", "FUNDER:bank-1").containsEntry("recommendation", "APPROVE");
    }

    @Test
    void twoFundersDecidingAtOnceSendOneDecision() throws Exception {
        SCF.always(r -> {
            if (r.method().equals("GET")) {
                return Reply.ok(FINANCING);
            }
            try {
                Thread.sleep(300);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return Reply.ok(FINANCING.replace("REQUESTED", "APPROVED"));
        });
        String id = review("it-2");

        List<Callable<Integer>> calls = new ArrayList<>();
        for (String funder : new String[] {"FUNDER:bank-1", "FUNDER:bank-2", "FUNDER:bank-3"}) {
            calls.add(() -> mvc.perform(post("/api/risk-agent/proposals/" + id + "/decision")
                            .header("X-Caller-Id", funder).header("X-Caller-Roles", "FUNDER")
                            .contentType(MediaType.APPLICATION_JSON).content("{\"decision\":\"APPROVE\"}"))
                    .andReturn().getResponse().getStatus());
        }
        List<Integer> statuses = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(3)) {
            for (Future<Integer> f : pool.invokeAll(calls)) {
                statuses.add(f.get());
            }
        }

        assertThat(statuses).containsOnlyOnce(200).filteredOn(s -> s != 200).containsOnly(409);
        assertThat(SCF.requests()).filteredOn(r -> r.method().equals("POST")).hasSize(1);
    }

    @Test
    void idempotencyKeysAndCallerIdsAreCaseSensitive() throws Exception {
        SCF.always(r -> Reply.ok(FINANCING));

        String upper = review("Case-A");
        String lower = review("case-a");

        assertThat(upper).isNotEqualTo(lower);
    }

    @Test
    void aSnapshotCheckCannotTakeAnInFlightDecisionAway() throws Exception {
        SCF.always(r -> Reply.ok(FINANCING));
        long id = Long.parseLong(review("it-race"));
        java.time.Instant now = java.time.Instant.now();

        assertThat(store.claim(id, Proposal.Decision.APPROVE, "FUNDER:bank-1", null, now)).isTrue();
        // A second funder's request read PENDING before the claim, then found the financing changed.
        assertThat(store.markStale(id, Proposal.Status.PENDING, now)).isFalse();
        assertThat(store.confirm(id, "APPROVED", now)).isTrue();
        assertThat(store.find(id).orElseThrow().status()).isEqualTo(Proposal.Status.CONFIRMED);
    }
}
