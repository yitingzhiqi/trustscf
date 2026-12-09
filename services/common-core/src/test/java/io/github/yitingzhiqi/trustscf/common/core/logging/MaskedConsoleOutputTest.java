package io.github.yitingzhiqi.trustscf.common.core.logging;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Configuration;

/** Boots a real application and checks what actually reaches the console, with and without the local profile. */
@ExtendWith(OutputCaptureExtension.class)
class MaskedConsoleOutputTest {

    @Configuration(proxyBeanMethods = false)
    static class EmptyApp {
    }

    @ParameterizedTest
    @ValueSource(strings = {"default", "local"})
    void secretsInLogMessagesAreMaskedOnTheConsole(String profile, CapturedOutput output) {
        var app = new SpringApplication(EmptyApp.class);
        app.setWebApplicationType(WebApplicationType.NONE);
        app.setAdditionalProfiles(profile);
        var context = app.run("--spring.application.name=mask-test");
        try {
            LoggerFactory.getLogger("mask-test").info("Created order for sku password=synthetic-secret phone 13812345678");
        } finally {
            context.close();
        }

        assertThat(output.getOut())
                .contains("\"message\":\"Created order for sku password=******")
                .contains("138****5678")
                .doesNotContain("synthetic-secret", "13812345678");
    }
}
