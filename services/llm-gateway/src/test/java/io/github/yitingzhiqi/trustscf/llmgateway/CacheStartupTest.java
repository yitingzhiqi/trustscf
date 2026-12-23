package io.github.yitingzhiqi.trustscf.llmgateway;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

class CacheStartupTest {

    private static final String PREFIX = "trustscf.llm-gateway.cache.";

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withInitializer(new ConfigDataApplicationContextInitializer())
            .withBean(Clock.class, Clock::systemUTC)
            .withUserConfiguration(GatewayConfiguration.class);

    @ParameterizedTest
    @CsvSource({
        "chat-ttl=0s,chat-ttl",
        "embedding-ttl=-1s,embedding-ttl",
        "max-entry-size=0B,max-entry-size",
        "max-entry-size=17MB,max-entry-size"
    })
    void invalidCacheConfigurationFailsStartupWithPropertyPath(String property, String path) {
        runner.withPropertyValues(PREFIX + property).run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).hasRootCauseInstanceOf(IllegalArgumentException.class)
                    .hasStackTraceContaining(PREFIX + path);
        });
    }

    @Test
    void disabledCacheWiresWithoutRedis() {
        runner.withPropertyValues(PREFIX + "enabled=false").run(context -> {
            assertThat(context).hasSingleBean(ResponseCaches.class).doesNotHaveBean(ResponseCache.class);
            assertThat(context.getBean(ResponseCaches.class).initialStatus()).isEqualTo("disabled");
        });
    }

    @ParameterizedTest
    @CsvSource({
        "semantic.callers=bad id,semantic.callers",
        "semantic.judge-model=openai/gpt,semantic.judge-model",
        "semantic.min-similarity=0,semantic.min-similarity"
    })
    void invalidSemanticConfigurationFailsStartupWithPropertyPath(String property, String path) {
        runner.withPropertyValues(PREFIX + "enabled=false", PREFIX + property).run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).hasRootCauseInstanceOf(IllegalArgumentException.class)
                    .hasStackTraceContaining(PREFIX + path);
        });
    }

    @Test
    void semanticCacheIsOffUntilACallerIsNamed() {
        runner.withPropertyValues(PREFIX + "enabled=false").run(context ->
                assertThat(context.getBean(SemanticSettings.class).callers()).isEmpty());
        runner.withPropertyValues(PREFIX + "enabled=false", PREFIX + "semantic.callers=knowledge, risk-agent")
                .run(context -> assertThat(context.getBean(SemanticSettings.class).callers())
                        .containsExactlyInAnyOrder("knowledge", "risk-agent"));
    }

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties({CacheSettings.class, SemanticSettings.class, GatewayProperties.class})
    @Import({ResponseCaches.Wiring.class, RedisResponseCache.class})
    static class GatewayConfiguration {
    }
}
