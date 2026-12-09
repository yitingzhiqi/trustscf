package io.github.yitingzhiqi.trustscf.common.idempotency;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Guards the wiring itself: the interceptor must be registered whenever a guard exists. */
class IdempotencyAutoConfigurationTest {

    @Configuration(proxyBeanMethods = false)
    static class InMemoryStoreConfig {

        @Bean
        IdempotencyStore store() {
            return new InMemoryIdempotencyStore(Clock.systemUTC());
        }
    }

    private static final AutoConfigurations AUTO_CONFIGURATIONS =
            AutoConfigurations.of(IdempotencyAutoConfiguration.class, IdempotencyWebAutoConfiguration.class);

    @Test
    void servletAppWithAStoreGetsGuardAndInterceptor() {
        new WebApplicationContextRunner()
                .withConfiguration(AUTO_CONFIGURATIONS)
                .withUserConfiguration(InMemoryStoreConfig.class)
                .withPropertyValues("spring.application.name=orders")
                .run(context -> {
                    assertThat(context).hasSingleBean(IdempotencyGuard.class);
                    assertThat(context).hasSingleBean(IdempotencyInterceptor.class);
                    var guard = context.getBean(IdempotencyGuard.class);
                    var attempt = guard.begin("k", java.time.Duration.ofSeconds(5));
                    assertThat(context.getBean(IdempotencyStore.class).get("idem:orders:k")).isEqualTo(attempt.token());
                });
    }

    @Test
    void nonWebAppGetsGuardButNoInterceptor() {
        new ApplicationContextRunner()
                .withConfiguration(AUTO_CONFIGURATIONS)
                .withUserConfiguration(InMemoryStoreConfig.class)
                .run(context -> {
                    assertThat(context).hasSingleBean(IdempotencyGuard.class);
                    assertThat(context).doesNotHaveBean(IdempotencyInterceptor.class);
                });
    }

    @Test
    void withoutRedisOrStoreNothingIsWired() {
        new WebApplicationContextRunner()
                .withConfiguration(AUTO_CONFIGURATIONS)
                .run(context -> {
                    assertThat(context).doesNotHaveBean(IdempotencyGuard.class);
                    assertThat(context).doesNotHaveBean(IdempotencyInterceptor.class);
                });
    }
}
