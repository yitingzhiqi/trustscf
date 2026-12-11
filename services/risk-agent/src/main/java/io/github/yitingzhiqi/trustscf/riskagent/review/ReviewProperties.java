package io.github.yitingzhiqi.trustscf.riskagent.review;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Settings under {@code trustscf.risk-agent.review} (T303).
 *
 * @param proposalTtl how long a proposal can be confirmed; after that the facts are considered old and the
 *                    funder must ask for a fresh review
 */
@ConfigurationProperties("trustscf.risk-agent.review")
public record ReviewProperties(@DefaultValue("30m") Duration proposalTtl) {
}
