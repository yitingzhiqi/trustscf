package io.github.yitingzhiqi.trustscf.riskagent.downstream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.yitingzhiqi.trustscf.riskagent.FakeHttp;
import io.github.yitingzhiqi.trustscf.riskagent.FakeHttp.Reply;
import io.github.yitingzhiqi.trustscf.riskagent.RiskAgentProperties;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;

class DownstreamConfigurationTest {

    private static RiskAgentProperties properties(String url) {
        var service = new RiskAgentProperties.Service(url, Duration.ofSeconds(1), Duration.ofSeconds(2));
        return new RiskAgentProperties(null, 6, 1024, List.of(),
                new RiskAgentProperties.ScfCore(url, "risk-agent", Duration.ofSeconds(1), Duration.ofSeconds(2)),
                service, service, service, service,
                new RiskAgentProperties.Iot(10, 5));
    }

    @Test
    void aMissingBaseUrlStopsTheService() {
        var config = new DownstreamConfiguration();
        assertThatThrownBy(() -> config.ledgerApi(properties(" "))).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("TRUSTSCF_RISK_AGENT_LEDGER_BASE_URL");
        assertThatThrownBy(() -> config.iotQueryApi(properties(null)))
                .hasMessageContaining("TRUSTSCF_RISK_AGENT_IOT_INGEST_BASE_URL");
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

            config.ledgerApi(props).verify("IOT:dev:B:20261209T0800Z", "ab");
            config.iotQueryApi(props).windows("B", 3);
            config.reconcileApi(props).arbitrate("7");
            config.knowledgeApi(props).answer(new KnowledgeApi.AnswerBody("q", null));

            assertThat(server.requests()).allSatisfy(r -> assertThat(r.header("X-Caller-Id")).isEqualTo("risk-agent"));
            assertThat(server.requests().get(1).path()).isEqualTo("/api/iot/batches/B/windows");
            assertThat(server.requests().get(1).param("limit")).isEqualTo("3");
        }
    }
}
