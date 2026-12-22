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
 * @param temperature  sampling temperature of every model call; {@code null} (empty) leaves the vendor default
 *                     (ADR-0035)
 * @param seed         sampling seed of every model call; {@code null} (empty) leaves the vendor default
 * @param allowedTools the tools the model is offered, by name; a name that matches no tool stops the
 *                     service at startup, and a write tool is refused whatever this says (ADR-0008)
 * @param scfCore      how to reach scf-core
 * @param reconcile    how to reach reconcile (reconciliation runs and chain arbitration)
 * @param ledger       how to reach ledger (anchor verification of IoT batch windows)
 * @param knowledge    how to reach knowledge (policy and contract questions; it calls a model itself, so its
 *                     read timeout is longer)
 * @param iotIngest    how to reach iot-ingest (batch temperature windows; it reads ClickHouse, the agent does not)
 * @param iot          limits of the IoT tools
 * @param audit        run lease and anchor polling interval
 */
@ConfigurationProperties("trustscf.risk-agent")
public record RiskAgentProperties(ModelProvider provider, @DefaultValue("6") int maxTurns,
        @DefaultValue("1024") int maxTokens, Double temperature, Integer seed,
        @DefaultValue("getReceivable") List<String> allowedTools,
        @DefaultValue ScfCore scfCore, @DefaultValue Service reconcile, @DefaultValue Service ledger,
        @DefaultValue Service knowledge, @DefaultValue Service iotIngest, @DefaultValue Iot iot, @DefaultValue Audit audit) {

    public RiskAgentProperties {
        if (temperature != null && !(temperature >= 0.0 && temperature <= 1.0)) {
            throw new IllegalArgumentException("trustscf.risk-agent.temperature must be within [0, 1]");
        }
        if (seed != null && seed < 0) {
            throw new IllegalArgumentException("trustscf.risk-agent.seed must not be negative");
        }
    }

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
     * @param maxWindows         windows of one batch read at most (10-minute windows: 2016 is two weeks, iot-ingest's cap)
     * @param maxVerifiedWindows windows checked against the chain per tool call, each one ledger request
     */
    public record Iot(@DefaultValue("2016") int maxWindows, @DefaultValue("50") int maxVerifiedWindows) {
    }

    public record Audit(@DefaultValue("5m") Duration runLease, @DefaultValue("5s") Duration anchorInterval) {

        public Audit {
            if (runLease.toMillis() < 1 || anchorInterval.toMillis() < 1) {
                throw new IllegalArgumentException("Audit durations must be at least one millisecond");
            }
        }
    }
}
