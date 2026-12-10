package io.github.yitingzhiqi.trustscf.p1demo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Test;

class DemoConfigTest {

    private static final String TOKEN = "0123456789abcdef0123456789abcdef";
    private static final Map<String, String> ENV = Map.of(DemoConfig.TOKEN_ENV, TOKEN);

    @Test
    void defaultsPointAtTheDemoPorts() {
        DemoConfig c = DemoConfig.parse(new String[0], ENV);

        assertThat(c.scfUrl()).hasToString("http://127.0.0.1:18081");
        assertThat(c.reconcileUrl()).hasToString("http://127.0.0.1:18082");
        assertThat(c.ledgerUrl()).hasToString("http://127.0.0.1:18080");
        assertThat(c.batchNo()).isEqualTo("BATCH-00000");
        assertThat(c.runId()).startsWith("demo-");
        assertThat(c.ledgerWait()).isEqualTo(Duration.ofSeconds(60));
    }

    @Test
    void readsOptions() {
        DemoConfig c = DemoConfig.parse(new String[] {"--batch", "BATCH-00007", "--run-id", "r1", "--scf-url",
                "http://scf:8080", "--ledger-wait", "PT5S"}, ENV);

        assertThat(c.batchNo()).isEqualTo("BATCH-00007");
        assertThat(c.runId()).isEqualTo("r1");
        assertThat(c.scfUrl()).hasToString("http://scf:8080");
        assertThat(c.ledgerWait()).isEqualTo(Duration.ofSeconds(5));
    }

    @Test
    void tokenComesFromTheEnvironmentAndIsNeverPrinted() {
        assertThatThrownBy(() -> DemoConfig.parse(new String[0], Map.of()))
                .hasMessageContaining(DemoConfig.TOKEN_ENV);
        assertThatThrownBy(() -> DemoConfig.parse(new String[0], Map.of(DemoConfig.TOKEN_ENV, "short")))
                .hasMessageContaining("32 bytes");
        assertThat(DemoConfig.parse(new String[0], ENV).toString()).doesNotContain(TOKEN).contains("***");
    }

    @Test
    void refusesIdsThatWouldBreakLedgerKeys() {
        assertThatThrownBy(() -> DemoConfig.parse(new String[] {"--batch", "B:1"}, ENV))
                .hasMessageContaining("--batch");
        assertThatThrownBy(() -> DemoConfig.parse(new String[] {"--run-id", "x".repeat(25)}, ENV))
                .hasMessageContaining("--run-id");
    }

    @Test
    void refusesUnknownOptionsMissingValuesAndBadUrls() {
        assertThatThrownBy(() -> DemoConfig.parse(new String[] {"--nope", "1"}, ENV))
                .hasMessageContaining("--nope");
        assertThatThrownBy(() -> DemoConfig.parse(new String[] {"--batch"}, ENV))
                .hasMessageContaining("--batch");
        assertThatThrownBy(() -> DemoConfig.parse(new String[] {"--ledger-url", "file:///etc/passwd"}, ENV))
                .hasMessageContaining("http");
        assertThatThrownBy(() -> DemoConfig.parse(new String[] {"--ledger-wait", "PT0S"}, ENV))
                .hasMessageContaining("positive");
        assertThatThrownBy(() -> DemoConfig.parse(new String[] {"--help"}, ENV)).hasMessage("help");
    }
}
