package io.github.yitingzhiqi.trustscf.riskagent;

import io.github.yitingzhiqi.trustscf.common.ai.ModelProvider;
import java.time.Duration;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Settings under {@code trustscf.risk-agent}.
 *
 * @param provider     model vendor for the agent; {@code null} means {@code trustscf.ai.default-chat-provider} (Qwen)
 * @param maxTurns     model calls per run, the final answer included (ADR-0008)
 * @param maxTokens    answer token limit of each model call
 * @param allowedTools the tools the model is offered, by name; a name that matches no tool stops the
 *                     service at startup, and a write tool is refused whatever this says (ADR-0008)
 * @param scfCore      how to reach scf-core
 * @param reconcile    how to reach reconcile (reconciliation runs and chain arbitration)
 * @param ledger       how to reach ledger (anchor verification of IoT batch windows)
 * @param knowledge    how to reach knowledge (policy and contract questions; it calls a model itself, so its
 *                     read timeout is longer)
 * @param clickhouse   how to read the IoT tables flink-jobs writes (ADR-0008: read-only account)
 * @param iot          limits of the IoT tools
 */
@ConfigurationProperties("trustscf.risk-agent")
public record RiskAgentProperties(ModelProvider provider, @DefaultValue("6") int maxTurns,
        @DefaultValue("1024") int maxTokens, @DefaultValue("getReceivable") List<String> allowedTools,
        @DefaultValue ScfCore scfCore, @DefaultValue Service reconcile, @DefaultValue Service ledger,
        @DefaultValue Service knowledge, @DefaultValue ClickHouse clickhouse, @DefaultValue Iot iot) {

    /**
     * @param baseUrl        e.g. {@code http://scf-core:8080}; required
     * @param callerId       sent as {@code X-Caller-Id}; scf-core authorises by the {@code RISK_AGENT} role,
     *                       the id is what its logs show
     * @param connectTimeout TCP connect timeout of one call
     * @param readTimeout    response timeout of one call
     */
    public record ScfCore(String baseUrl, @DefaultValue("risk-agent") String callerId,
            @DefaultValue("2s") Duration connectTimeout, @DefaultValue("5s") Duration readTimeout) {
    }

    /**
     * A service reached over HTTP. Every request carries {@code X-Caller-Id} ({@link ScfCore#callerId()}).
     *
     * @param baseUrl        e.g. {@code http://reconcile:8080}; required
     * @param connectTimeout TCP connect timeout of one call
     * @param readTimeout    response timeout of one call
     */
    public record Service(String baseUrl, @DefaultValue("2s") Duration connectTimeout,
            @DefaultValue("5s") Duration readTimeout) {
    }

    /**
     * ClickHouse's HTTP interface. The account must be read-only (SELECT on {@code iot_batch_anchor} only);
     * queries are sent as GET, which ClickHouse also runs read-only.
     *
     * @param baseUrl  e.g. {@code http://clickhouse:8123}; required
     * @param database database holding the flink-jobs tables
     * @param username read-only account
     * @param password its password, from the environment only
     */
    public record ClickHouse(String baseUrl, @DefaultValue("default") String database,
            @DefaultValue("default") String username, String password,
            @DefaultValue("2s") Duration connectTimeout, @DefaultValue("10s") Duration readTimeout) {

        @Override
        public String toString() {
            return "ClickHouse[baseUrl=" + baseUrl + ", database=" + database + ", username=" + username + "]";
        }
    }

    /**
     * @param maxWindows         windows of one batch read at most (10-minute windows: 2016 is two weeks)
     * @param maxVerifiedWindows windows checked against the chain per tool call, each one ledger request
     */
    public record Iot(@DefaultValue("2016") int maxWindows, @DefaultValue("50") int maxVerifiedWindows) {
    }
}
