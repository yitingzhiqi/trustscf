package io.github.yitingzhiqi.trustscf.flink.spike;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;
import org.junit.jupiter.api.Test;

class JobConfigTest {

    private static final Map<String, String> MINIMAL = Map.of(
            "KAFKA_BOOTSTRAP_SERVERS", "kafka:9092",
            "CLICKHOUSE_URL", "http://clickhouse:8123",
            "CLICKHOUSE_PASSWORD", "s3cr3t-value");

    @Test
    void appliesDefaults() {
        JobConfig c = JobConfig.fromEnv(MINIMAL);
        assertThat(c.kafkaTopic()).isEqualTo("iot.telemetry.raw");
        assertThat(c.clickhouseTable()).isEqualTo("iot_telemetry_raw");
        assertThat(c.checkpointIntervalMs()).isEqualTo(10_000);
    }

    @Test
    void neverPrintsThePassword() {
        assertThat(JobConfig.fromEnv(MINIMAL).toString()).doesNotContain("s3cr3t-value").contains("password=***");
    }

    @Test
    void failsFastOnMissingOrInvalidSettings() {
        assertThatThrownBy(() -> JobConfig.fromEnv(Map.of("CLICKHOUSE_URL", "x")))
                .hasMessageContaining("KAFKA_BOOTSTRAP_SERVERS");
        assertThatThrownBy(() -> JobConfig.fromEnv(Map.of("KAFKA_BOOTSTRAP_SERVERS", "k", "CLICKHOUSE_URL", " ")))
                .hasMessageContaining("CLICKHOUSE_URL");
        Map<String, String> tooFast = new java.util.HashMap<>(MINIMAL);
        tooFast.put("CHECKPOINT_INTERVAL_MS", "10");
        assertThatThrownBy(() -> JobConfig.fromEnv(tooFast)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void buildsTheClickHouseSinkWithoutConnecting() {
        assertThat(IotTelemetryJob.clickHouseSink(JobConfig.fromEnv(MINIMAL), false)).isNotNull();
    }
}
