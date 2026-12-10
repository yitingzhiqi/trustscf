package io.github.yitingzhiqi.trustscf.knowledge;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;

/**
 * Replaces the real {@code ModelClient} (its auto-configuration backs off when one exists) with
 * {@link FakeModelClient}: the tests never call a paid model.
 */
@TestConfiguration(proxyBeanMethods = false)
public class FakeModelConfig {

    @Bean
    FakeModelClient fakeModelClient() {
        return new FakeModelClient();
    }
}
