package io.github.yitingzhiqi.trustscf.flink.iot;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

class JobConfigTest {

    static Map<String, String> minimal() {
        Map<String, String> env = new HashMap<>();
        env.put("KAFKA_BOOTSTRAP_SERVERS", "kafka:9092");
        env.put("CLICKHOUSE_URL", "http://clickhouse:8123");
        env.put("CLICKHOUSE_PASSWORD", "ch-secret-value");
        env.put("S3_ENDPOINT", "http://seaweedfs:8333");
        env.put("S3_ACCESS_KEY", "access-value");
        env.put("S3_SECRET_KEY", "s3-secret-value");
        env.put("TRUSTSCF_LEDGER_URL", "http://ledger:8080");
        return env;
    }

    @Test
    void defaultsFollowTheEnvironment() {
        Map<String, String> env = minimal();
        env.put("TRUSTSCF_ENV", "ci-42");
        JobConfig c = JobConfig.fromEnv(env);
        assertThat(c.kafkaTopic()).isEqualTo("ci-42.trustscf.iot.telemetry");
        assertThat(c.kafkaGroupId()).isEqualTo("ci-42.trustscf-flink-iot-batch");
        assertThat(c.window()).isEqualTo(Duration.ofMinutes(10));
        assertThat(c.outOfOrderness()).isEqualTo(Duration.ofMinutes(2));
        assertThat(c.clickhouseBatchTable()).isEqualTo("iot_batch_anchor");
        assertThat(c.s3().bucket()).isEqualTo("trustscf-iot");
        assertThat(c.ledger().baseUrl()).isEqualTo("http://ledger:8080");
        assertThat(JobConfig.fromEnv(minimal()).env()).isEqualTo("dev");
    }

    @Test
    void secretsNeverAppearInToString() {
        String text = JobConfig.fromEnv(minimal()).toString();
        assertThat(text).doesNotContain("ch-secret-value", "s3-secret-value", "access-value").contains("***");
    }

    @Test
    void failsFastOnMissingSettings() {
        for (String name : minimal().keySet()) {
            if (name.equals("CLICKHOUSE_PASSWORD")) {
                continue;
            }
            Map<String, String> env = minimal();
            env.remove(name);
            assertThatThrownBy(() -> JobConfig.fromEnv(env)).as(name).hasMessageContaining(name);
        }
    }

    @Test
    void rejectsWindowsThatDoNotTileADay() {
        for (String bad : new String[] {"PT30S", "PT7M", "PT90S", "P2D", "-PT10M"}) {
            Map<String, String> env = minimal();
            env.put("ANCHOR_WINDOW", bad);
            assertThatThrownBy(() -> JobConfig.fromEnv(env)).as(bad).isInstanceOf(IllegalArgumentException.class);
        }
        Map<String, String> env = minimal();
        env.put("ANCHOR_WINDOW", "PT1H");
        assertThat(JobConfig.fromEnv(env).window()).isEqualTo(Duration.ofHours(1));
    }

    @Test
    void rejectsAnEnvironmentThatWouldBreakKeys() {
        Map<String, String> env = minimal();
        env.put("TRUSTSCF_ENV", "dev/prod");
        assertThatThrownBy(() -> JobConfig.fromEnv(env)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void sinksBuildOffline() {
        JobConfig c = JobConfig.fromEnv(minimal());
        assertThat(IotBatchAnchorJob.clickHouseSink(c, c.clickhouseRawTable(), false)).isNotNull();
    }
}
