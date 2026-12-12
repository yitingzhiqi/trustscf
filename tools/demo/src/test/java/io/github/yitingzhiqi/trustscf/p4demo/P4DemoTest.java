package io.github.yitingzhiqi.trustscf.p4demo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;
import org.junit.jupiter.api.Test;

class P4DemoTest {

    @Test
    void percentilesUseNearestRankAndPreserveSamples() {
        long[] samples = {60, 10, 30, 20, 40};
        assertThat(P4Demo.percentile(samples, 50)).isEqualTo(30);
        assertThat(P4Demo.percentile(samples, 90)).isEqualTo(60);
        assertThat(samples).containsExactly(60, 10, 30, 20, 40);
    }

    @Test
    void failedAssertionNamesStageAndCondition() {
        assertThatThrownBy(() -> P4Demo.check("B", false, "expected X-Gateway-Attempts: 1"))
                .isInstanceOf(P4Demo.DemoFailure.class).hasMessage("[B] expected X-Gateway-Attempts: 1");
    }

    @Test
    void checksAllRedactionTypesOnTheSpecificRequest() {
        String line = """
                {"level":"INFO","message":"LLM gateway request","callerId":"demo-pii",
                 "redactions":{"PHONE":1,"ID_CARD":1,"BANK_CARD":1,"EMAIL":1}}
                """;
        assertThat(P4Redaction.hasFourTypes(line)).isTrue();
        assertThat(P4Redaction.hasFourTypes(line.replace("demo-pii", "demo-app"))).isFalse();
        assertThat(P4Redaction.hasFourTypes(line.replace("\"EMAIL\":1", "\"EMAIL\":0"))).isFalse();
        assertThat(P4Redaction.hasFourTypes("startup banner")).isFalse();
    }

    @Test
    void formatsUsageWithoutCoercingMoneyAndRejectsNumericAmounts() {
        var usage = P4Demo.JSON.readTree("""
                {"items":[{"callerId":"demo-app","provider":"qwen","model":"qwen-plus","currency":"CNY",
                 "requests":2,"cacheHits":1,"cost":"0.00000800","savedCost":"0.00000800"}],
                 "totals":[{"currency":"CNY","requests":2,"cost":"0.00000800","savedCost":"0.00000800"}]}
                """);
        assertThat(P4Usage.requests(usage.path("items"))).isEqualTo(2);
        assertThat(P4Usage.format(usage)).contains(
                "demo-app | qwen/qwen-plus | CNY | 2 | 1 | 0.00000800 | 0.00000800",
                "CNY | requests 2 | cost 0.00000800 | saved 0.00000800");
        assertThatThrownBy(() -> P4Usage.amount(P4Demo.JSON.readTree("{\"cost\":0}"), "cost", false))
                .hasMessage("[H] cost must be an eight-decimal string");
        assertThatThrownBy(() -> P4Usage.verify(usage, Map.of("demo-app", 3)))
                .hasMessage("[H] demo-app must have 3 billed requests");
    }
}
