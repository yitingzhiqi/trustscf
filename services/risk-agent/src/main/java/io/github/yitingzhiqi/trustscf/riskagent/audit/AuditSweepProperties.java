package io.github.yitingzhiqi.trustscf.riskagent.audit;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Settings under {@code trustscf.risk-agent.audit-sweep} (T618, ADR-0042).
 *
 * @param initialDelay wait after startup before the first sweep
 * @param interval     pause between the end of one sweep and the start of the next
 * @param anchorGrace  how long a completed run may be missing on chain before that is reported; anchoring is
 *                     asynchronous in both risk-agent and ledger
 */
@ConfigurationProperties("trustscf.risk-agent.audit-sweep")
public record AuditSweepProperties(@DefaultValue("1m") Duration initialDelay, @DefaultValue("1h") Duration interval,
        @DefaultValue("15m") Duration anchorGrace) {

    public AuditSweepProperties {
        if (initialDelay.isNegative() || interval.toMillis() < 1 || anchorGrace.isNegative()) {
            throw new IllegalArgumentException(
                    "trustscf.risk-agent.audit-sweep needs a positive interval and no negative durations");
        }
    }
}
