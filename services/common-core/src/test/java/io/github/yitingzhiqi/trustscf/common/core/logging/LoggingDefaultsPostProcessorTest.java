package io.github.yitingzhiqi.trustscf.common.core.logging;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.mock.env.MockEnvironment;

class LoggingDefaultsPostProcessorTest {

    private final LoggingDefaultsPostProcessor processor = new LoggingDefaultsPostProcessor();

    @Test
    void enablesStructuredLogsWithMaskingByDefault() {
        var environment = new MockEnvironment();

        processor.postProcessEnvironment(environment, new SpringApplication());

        assertThat(environment.getProperty("logging.structured.format.console")).isEqualTo("ecs");
        assertThat(environment.getProperty("logging.structured.json.customizer"))
                .isEqualTo(MaskingJsonMembersCustomizer.class.getName());
    }

    @Test
    void serviceSettingsWinOverDefaults() {
        var environment = new MockEnvironment().withProperty("logging.structured.format.console", "logstash");

        processor.postProcessEnvironment(environment, new SpringApplication());

        assertThat(environment.getProperty("logging.structured.format.console")).isEqualTo("logstash");
    }

    @Test
    void localProfileKeepsHumanReadableConsole() {
        var environment = new MockEnvironment();
        environment.setActiveProfiles("local");

        processor.postProcessEnvironment(environment, new SpringApplication());

        assertThat(environment.getProperty("logging.structured.format.console")).isNull();
        assertThat(environment.getProperty("logging.structured.json.customizer")).isNotNull();
    }
}
