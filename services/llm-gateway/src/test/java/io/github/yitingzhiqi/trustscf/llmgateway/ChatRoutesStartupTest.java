package io.github.yitingzhiqi.trustscf.llmgateway;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

class ChatRoutesStartupTest {

    @ParameterizedTest
    @ValueSource(strings = {
        "model=unknown/*",
        "primary=claude/model",
        "model=qwen/model*",
        "fallbacks[0]=bare",
        "fallbacks[0]=deepseek/one,fallbacks[1]=deepseek/two,fallbacks[2]=openai/three"
    })
    void invalidRuleFailsStartupWithRuleIndex(String invalid) {
        String prefix = "trustscf.llm-gateway.routes[1].";
        String[] properties = java.util.Arrays.stream(invalid.split(","))
                .map(property -> prefix + property).toArray(String[]::new);
        new ApplicationContextRunner()
                .withInitializer(new ConfigDataApplicationContextInitializer())
                .withUserConfiguration(GatewayConfiguration.class)
                .withPropertyValues("trustscf.llm-gateway.routes[0].model=qwen/*", prefix + "model=*")
                .withPropertyValues(properties)
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure()).hasRootCauseInstanceOf(IllegalArgumentException.class)
                            .hasStackTraceContaining("trustscf.llm-gateway.routes[1]:");
                });
    }

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(GatewayProperties.class)
    @Import(ProxyService.class)
    static class GatewayConfiguration {
    }
}
