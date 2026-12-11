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

    private static RiskAgentProperties properties(String url, String password) {
        var service = new RiskAgentProperties.Service(url, Duration.ofSeconds(1), Duration.ofSeconds(2));
        return new RiskAgentProperties(null, 6, 1024, List.of(),
                new RiskAgentProperties.ScfCore(url, "risk-agent", Duration.ofSeconds(1), Duration.ofSeconds(2)),
                service, service, service,
                new RiskAgentProperties.ClickHouse(url, "trustscf_dev", "risk_agent_ro", password,
                        Duration.ofSeconds(1), Duration.ofSeconds(2)),
                new RiskAgentProperties.Iot(10, 5));
    }

    @Test
    void aMissingBaseUrlStopsTheService() {
        var config = new DownstreamConfiguration();
        assertThatThrownBy(() -> config.ledgerApi(properties(" ", null))).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("TRUSTSCF_RISK_AGENT_LEDGER_BASE_URL");
        assertThatThrownBy(() -> config.iotWindowStore(properties(null, null)))
                .hasMessageContaining("TRUSTSCF_RISK_AGENT_CLICKHOUSE_BASE_URL");
    }

    @Test
    void everyDownstreamCallCarriesTheCallerIdAndClickhouseItsReadOnlyAccount() {
        try (FakeHttp server = new FakeHttp()) {
            server.always(r -> r.path().startsWith("/api/ledger") ? Reply.ok("{\"status\":\"MATCH\"}")
                    : r.path().startsWith("/api/reconcile") ? Reply.ok("{\"verdict\":\"AUTHENTIC\",\"documents\":[]}")
                    : r.path().startsWith("/api/knowledge") ? Reply.ok("{\"answered\":false}")
                    : Reply.ok("{\"data\":[]}"));
            var config = new DownstreamConfiguration();
            var props = properties(server.url(""), "s3cret");

            config.ledgerApi(props).verify("IOT:dev:B:20261209T0800Z", "ab");
            config.iotWindowStore(props).windows("B", 3);
            config.reconcileApi(props).arbitrate("7");
            config.knowledgeApi(props).answer(new KnowledgeApi.AnswerBody("q", null));

            assertThat(server.requests()).allSatisfy(r -> assertThat(r.header("X-Caller-Id")).isEqualTo("risk-agent"));
            assertThat(server.requests().get(1).header("X-ClickHouse-User")).isEqualTo("risk_agent_ro");
            assertThat(server.requests().get(1).header("X-ClickHouse-Key")).isEqualTo("s3cret");
        }
    }

    @Test
    void theClickhousePasswordStaysOutOfToString() {
        assertThat(properties("http://ch:8123", "s3cret").clickhouse().toString()).doesNotContain("s3cret");
    }
}
