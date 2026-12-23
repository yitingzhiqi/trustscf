package io.github.yitingzhiqi.trustscf.llmgateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Clock;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.json.JsonMapper;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class BillingConfigurationTest {

    @ParameterizedTest
    @CsvSource({
        "prices[1].model=qwen/test, prices[1].model duplicates",
        "prices[0].model=claude/test, prices[0].model must use a supported provider",
        "prices[0].model=qwen/*, prices[0].model must use a supported provider",
        "prices[0].input-per-million=-1, prices[0].input-per-million must be non-negative",
        "prices[0].currency=cny, prices[0].currency must be three uppercase letters",
        "queue-capacity=0, queue-capacity must be positive",
        "spool.max-size=0B, spool.max-size must be positive"
    })
    void rejectsInvalidBillingConfiguration(String property, String cause) {
        var prefix = "trustscf.llm-gateway.billing.";
        var currency = property.startsWith("prices[0].currency") ? property : "prices[0].currency=CNY";
        var model = property.startsWith("prices[0].model") ? property : "prices[0].model=qwen/test";
        var input = property.startsWith("prices[0].input") ? property : "prices[0].input-per-million=1";
        new ApplicationContextRunner().withUserConfiguration(Validation.class).withPropertyValues(
                prefix + model, prefix + currency, prefix + input, prefix + "prices[0].output-per-million=1",
                prefix + "prices[1].currency=CNY", prefix + "prices[1].input-per-million=1",
                prefix + "prices[1].output-per-million=1",
                prefix + (property.startsWith("prices[1].model") ? property : "prices[1].model=qwen/other"),
                prefix + (property.startsWith("queue-capacity") ? property : "queue-capacity=1"),
                prefix + (property.startsWith("spool.") ? property : "spool.max-size=1MB"))
                .run(context -> assertThat(context.getStartupFailure())
                        .hasRootCauseInstanceOf(IllegalArgumentException.class)
                        .hasStackTraceContaining("billing." + cause));
    }

    @Test
    void disabledStartsWithUnusableJdbcSettingsAndHasNoDataSourceFlywayOrWriter() {
        new WebApplicationContextRunner().withInitializer(new ConfigDataApplicationContextInitializer())
                .withUserConfiguration(LlmGatewayApplication.class)
                .withPropertyValues("trustscf.llm-gateway.billing.enabled=false",
                        "trustscf.llm-gateway.cache.enabled=false", "trustscf.llm-gateway.rate-limit.enabled=false",
                        "spring.datasource.url=jdbc:mysql://127.0.0.1:1/unused",
                        "spring.datasource.driver-class-name=example.UnavailableDriver")
                .run(context -> {
                    assertThat(context).hasNotFailed().doesNotHaveBean(DataSource.class).doesNotHaveBean(Flyway.class)
                            .doesNotHaveBean(UsageWriter.class).doesNotHaveBean(UsageSpool.class)
                            .doesNotHaveBean(UsageStore.class);
                    MockMvcBuilders.webAppContextSetup(context.getSourceApplicationContext()).build()
                            .perform(get("/v1/usage"))
                            .andExpect(status().isNotFound())
                            .andExpect(jsonPath("$.error.code").value("billing_disabled"));
                });
    }

    @Test
    void defaultDeepSeekFlashPriceIsUsedForBilling() {
        new ApplicationContextRunner().withInitializer(new ConfigDataApplicationContextInitializer())
                .withUserConfiguration(Validation.class)
                .withPropertyValues("trustscf.llm-gateway.billing.enabled=true")
                .run(context -> {
                    var settings = context.getBean(BillingSettings.class);
                    var billing = new BillingUsage(settings, row -> { }, Clock.systemUTC());
                    var served = ModelTarget.parse("deepseek/deepseek-flash");
                    var usage = JsonMapper.builder().build().readTree("""
                            {"prompt_tokens":1000000,"completion_tokens":1000000}
                            """);
                    var row = billing.prepare("test", ChatRoutes.CHAT, "deepseek", "deepseek-flash",
                            served, 200, usage, "miss", null, 1);
                    assertThat(row.priceMissing()).isFalse();
                    assertThat(row.currency()).isEqualTo("CNY");
                    assertThat(row.inputPrice()).isEqualByComparingTo("2");
                    assertThat(row.outputPrice()).isEqualByComparingTo("8");
                    assertThat(row.cost()).isEqualByComparingTo("10");
                });
    }

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(BillingSettings.class)
    static class Validation {
    }
}
