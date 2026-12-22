package io.github.yitingzhiqi.trustscf.riskagent.downstream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.yitingzhiqi.trustscf.riskagent.FakeHttp;
import io.github.yitingzhiqi.trustscf.riskagent.FakeHttp.Reply;
import io.github.yitingzhiqi.trustscf.riskagent.RiskAgentProperties;
import io.micrometer.observation.ObservationRegistry;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;

class DownstreamConfigurationTest {

    private static RiskAgentProperties properties(String url) {
        var service = new RiskAgentProperties.Service(url, Duration.ofSeconds(1), Duration.ofSeconds(2));
        return new RiskAgentProperties(null, 6, 1024, null, null, List.of(),
                new RiskAgentProperties.ScfCore(url, "risk-agent", Duration.ofSeconds(1), Duration.ofSeconds(2)),
                service, service, service, service,
                new RiskAgentProperties.Iot(10, 5), null);
    }

    @Test
    void aMissingBaseUrlStopsTheService() {
        var config = new DownstreamConfiguration();
        assertThatThrownBy(() -> config.ledgerApi(properties(" "), ObservationRegistry.NOOP)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("TRUSTSCF_RISK_AGENT_LEDGER_BASE_URL");
        assertThatThrownBy(() -> config.iotQueryApi(properties(null), ObservationRegistry.NOOP))
                .hasMessageContaining("TRUSTSCF_RISK_AGENT_IOT_INGEST_BASE_URL");
    }

    @Test
    void sendsTheRunSummaryToTheLedgerAnchorEndpoint() {
        try (FakeHttp server = new FakeHttp()) {
            server.then(new Reply(202, "{\"duplicate\":true}"));
            var ledger = new DownstreamConfiguration().ledgerApi(properties(server.url("")), ObservationRegistry.NOOP);
            String businessKey = "agent-run:01234567-89ab-cdef-0123-456789abcdef";
            String hash = "a".repeat(64);
            assertThat(ledger.anchor(new LedgerApi.AnchorBody(businessKey, hash)).getStatusCode().value())
                    .isEqualTo(202);
            assertThat(server.requests()).singleElement().satisfies(request -> {
                assertThat(request.method()).isEqualTo("POST");
                assertThat(request.path()).isEqualTo("/api/ledger/anchors");
                var body = tools.jackson.databind.json.JsonMapper.builder().build().readTree(request.body());
                assertThat(body.path("businessKey").asString()).isEqualTo(businessKey);
                assertThat(body.path("hash").asString()).isEqualTo(hash);
            });
        }
    }

    @Test
    void everyDownstreamCallCarriesTheCallerId() {
        try (FakeHttp server = new FakeHttp()) {
            server.always(r -> r.path().startsWith("/api/ledger") ? Reply.ok("{\"status\":\"MATCH\"}")
                    : r.path().startsWith("/api/reconcile") ? Reply.ok("{\"verdict\":\"AUTHENTIC\",\"documents\":[]}")
                    : r.path().startsWith("/api/knowledge") ? Reply.ok("{\"answered\":false}")
                    : Reply.ok("{\"batchId\":\"B\",\"windows\":[],\"truncated\":false}"));
            var config = new DownstreamConfiguration();
            var props = properties(server.url(""));

            config.ledgerApi(props, ObservationRegistry.NOOP).verify("IOT:dev:B:20261209T0800Z", "ab");
            config.iotQueryApi(props, ObservationRegistry.NOOP).windows("B", 3);
            config.reconcileApi(props, ObservationRegistry.NOOP).arbitrate("7");
            config.knowledgeApi(props, ObservationRegistry.NOOP).answer(new KnowledgeApi.AnswerBody("q", null));

            assertThat(server.requests()).allSatisfy(r -> assertThat(r.header("X-Caller-Id")).isEqualTo("risk-agent"));
            assertThat(server.requests().get(1).path()).isEqualTo("/api/iot/batches/B/windows");
            assertThat(server.requests().get(1).param("limit")).isEqualTo("3");
        }
    }
}
