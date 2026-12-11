package io.github.yitingzhiqi.trustscf.llmgateway;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.MapPropertySource;

class RateLimitStartupTest {

    private static final String PREFIX = "trustscf.llm-gateway.rate-limit.";

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withInitializer(new ConfigDataApplicationContextInitializer())
            .withUserConfiguration(GatewayConfiguration.class);

    @ParameterizedTest
    @CsvSource({
        "defaults.requests-per-minute=0,defaults.requests-per-minute",
        "defaults.tokens-per-day=-1,defaults.tokens-per-day",
        "callers.risk-agent.requests-per-minute=0,callers[risk-agent].requests-per-minute",
        "callers.risk-agent.tokens-per-day=-1,callers[risk-agent].tokens-per-day",
        "callers[bad/caller].tokens-per-day=1,callers[bad/caller]",
        "callers.bad/caller.tokens-per-day=1,callers[bad/caller]"
    })
    void invalidLimitFailsStartupWithPropertyPath(String property, String path) {
        runner.withPropertyValues(PREFIX + property).run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).hasRootCauseInstanceOf(IllegalArgumentException.class)
                    .hasStackTraceContaining(PREFIX + path);
        });
    }

    @Test
    void callerOverrideMatchesExactlyAndInheritsOtherLimit() {
        runner.withInitializer(context -> context.getEnvironment().getPropertySources().addFirst(
                new MapPropertySource("callerOverrides", Map.of(
                        PREFIX + "defaults.tokens-per-day", "100",
                        PREFIX + "callers.risk-agent.requests-per-minute", "90",
                        PREFIX + "callers[Risk.Agent:v1].requests-per-minute", "120"))))
                .run(context -> {
                    var settings = context.getBean(RateLimitSettings.class);
                    assertThat(settings.forCaller("risk-agent")).isEqualTo(new RateLimitSettings.Limits(90, 100));
                    assertThat(settings.forCaller("Risk.Agent:v1")).isEqualTo(new RateLimitSettings.Limits(120, 100));
                    assertThat(settings.forCaller("risk.agent:v1")).isEqualTo(new RateLimitSettings.Limits(60, 100));
                });
    }

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(RateLimitSettings.class)
    @Import(CallerRateLimits.Wiring.class)
    static class GatewayConfiguration {
    }
}
