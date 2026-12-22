package io.github.yitingzhiqi.trustscf.riskagent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import io.github.yitingzhiqi.trustscf.riskagent.FakeHttp.Reply;
import io.github.yitingzhiqi.trustscf.riskagent.review.InMemoryProposalStore;
import io.github.yitingzhiqi.trustscf.riskagent.review.ProposalStore;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.convention.TestBean;
import org.springframework.test.web.servlet.MockMvc;

/** One agent run, one trace: from gateway-edge through this service to llm-gateway and scf-core (ADR-0038). */
@SpringBootTest(properties = {NoDatabase.EXCLUDE, "trustscf.ai.gateway.enabled=true"})
@AutoConfigureMockMvc
class TracePropagationTest extends NoDatabase {

    private static final String TRACE_ID = "4bf92f3577b34da6a3ce929d0e0e4736";

    @TestBean
    ProposalStore proposals;

    static ProposalStore proposals() {
        return new InMemoryProposalStore();
    }

    static final FakeHttp LLM_GATEWAY = new FakeHttp();
    static final FakeHttp SCF = new FakeHttp();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("trustscf.ai.gateway.base-url", () -> LLM_GATEWAY.url(""));
        registry.add("trustscf.ai.max-retries", () -> "0");
        for (String service : new String[] {"scf-core", "reconcile", "ledger", "knowledge", "iot-ingest"}) {
            registry.add("trustscf.risk-agent." + service + ".base-url", () -> SCF.url(""));
        }
    }

    @AfterAll
    static void stop() {
        LLM_GATEWAY.close();
        SCF.close();
    }

    @Autowired
    MockMvc mvc;

    @Test
    void modelTurnsAndToolCallsContinueTheIncomingTrace() throws Exception {
        LLM_GATEWAY.then(Reply.ok(FakeHttp.toolCall("call_1", "getReceivable", "{\"receivableId\":\"42\"}")))
                .then(Reply.ok(FakeHttp.chatAnswer("ok")));
        SCF.then(Reply.ok(FakeHttp.RECEIVABLE_42));

        mvc.perform(post("/api/risk-agent/runs").header("traceparent", "00-" + TRACE_ID + "-00f067aa0ba902b7-01")
                        .header("X-Caller-Id", "FUNDER:bank-1").header("X-Caller-Roles", "FUNDER")
                        .header("Idempotency-Key", "trace").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"x\"}"))
                .andExpect(status().isOk());

        assertThat(LLM_GATEWAY.requests()).hasSize(2);
        assertThat(SCF.requests()).hasSize(1);
        var parents = Stream.concat(LLM_GATEWAY.requests().stream(), SCF.requests().stream())
                .map(request -> request.header("traceparent")).toList();
        assertThat(parents).allSatisfy(parent -> assertThat(parent).startsWith("00-" + TRACE_ID + "-"))
                // Each call has a span of its own.
                .doesNotHaveDuplicates();
    }
}
