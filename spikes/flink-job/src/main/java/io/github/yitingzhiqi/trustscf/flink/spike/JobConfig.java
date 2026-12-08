package io.github.yitingzhiqi.trustscf.flink.spike;

import java.io.Serializable;
import java.util.Map;
import java.util.Objects;

/**
 * Job settings from environment variables (AGENTS.md: configuration from the environment, secrets
 * only in .env or the deployment's secret store). {@link #toString()} never prints the password.
 */
public record JobConfig(
        String kafkaBootstrapServers,
        String kafkaTopic,
        String kafkaGroupId,
        String clickhouseUrl,
        String clickhouseUser,
        String clickhousePassword,
        String clickhouseDatabase,
        String clickhouseTable,
        long checkpointIntervalMs) implements Serializable {

    public JobConfig {
        Objects.requireNonNull(clickhousePassword, "clickhousePassword");
        if (checkpointIntervalMs < 1_000) {
            throw new IllegalArgumentException("Checkpoint interval must be at least 1000 ms");
        }
    }

    public static JobConfig fromEnv(Map<String, String> env) {
        return new JobConfig(
                required(env, "KAFKA_BOOTSTRAP_SERVERS"),
                env.getOrDefault("KAFKA_TOPIC", "iot.telemetry.raw"),
                env.getOrDefault("KAFKA_GROUP_ID", "trustscf-flink-telemetry"),
                required(env, "CLICKHOUSE_URL"),
                env.getOrDefault("CLICKHOUSE_USER", "default"),
                env.getOrDefault("CLICKHOUSE_PASSWORD", ""),
                env.getOrDefault("CLICKHOUSE_DATABASE", "trustscf"),
                env.getOrDefault("CLICKHOUSE_TABLE", "iot_telemetry_raw"),
                Long.parseLong(env.getOrDefault("CHECKPOINT_INTERVAL_MS", "10000")));
    }

    private static String required(Map<String, String> env, String name) {
        String value = env.get(name);
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("Missing environment variable " + name);
        }
        return value;
    }

    @Override
    public String toString() {
        return "JobConfig[kafka=" + kafkaBootstrapServers + ", topic=" + kafkaTopic + ", group=" + kafkaGroupId
                + ", clickhouse=" + clickhouseUrl + ", user=" + clickhouseUser + ", password=***"
                + ", table=" + clickhouseDatabase + "." + clickhouseTable
                + ", checkpointIntervalMs=" + checkpointIntervalMs + "]";
    }
}
