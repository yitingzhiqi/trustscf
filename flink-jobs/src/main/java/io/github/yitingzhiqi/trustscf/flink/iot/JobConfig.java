package io.github.yitingzhiqi.trustscf.flink.iot;

import java.io.Serializable;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;

/**
 * Job settings from environment variables (AGENTS.md: configuration from the environment, secrets only in
 * .env or the deployment's secret store). {@link #toString()} never prints a password or key.
 *
 * @param env                 {@code TRUSTSCF_ENV}; prefixes the Kafka topic, ledger keys and object keys
 * @param window              length of the event-time tumbling window that makes one Merkle batch
 * @param outOfOrderness      how far behind the newest reading another may arrive and still count
 * @param idleness            a source split silent this long stops holding back the watermark
 */
public record JobConfig(
        String env,
        String kafkaBootstrapServers,
        String kafkaTopic,
        String kafkaGroupId,
        String clickhouseUrl,
        String clickhouseUser,
        String clickhousePassword,
        String clickhouseDatabase,
        String clickhouseRawTable,
        String clickhouseBatchTable,
        S3ObjectStore.Config s3,
        HttpLedgerClient.Config ledger,
        Duration window,
        Duration outOfOrderness,
        Duration idleness,
        long checkpointIntervalMs) implements Serializable {

    public JobConfig {
        BatchKeys.env(env);
        Objects.requireNonNull(clickhousePassword, "clickhousePassword");
        Objects.requireNonNull(s3, "s3");
        Objects.requireNonNull(ledger, "ledger");
        if (window.isNegative() || window.toMillis() < 60_000 || window.toMillis() % 60_000 != 0
                || Duration.ofDays(1).toMillis() % window.toMillis() != 0) {
            throw new IllegalArgumentException("Window must be whole minutes that divide a day, e.g. PT10M or PT1H");
        }
        if (outOfOrderness.isNegative() || idleness.isNegative() || idleness.isZero()) {
            throw new IllegalArgumentException("Out-of-orderness must be >= 0 and idleness > 0");
        }
        if (checkpointIntervalMs < 1_000) {
            throw new IllegalArgumentException("Checkpoint interval must be at least 1000 ms");
        }
    }

    public static JobConfig fromEnv(Map<String, String> env) {
        String trustscfEnv = env.getOrDefault("TRUSTSCF_ENV", "dev");
        return new JobConfig(
                trustscfEnv,
                required(env, "KAFKA_BOOTSTRAP_SERVERS"),
                env.getOrDefault("KAFKA_TOPIC", trustscfEnv + ".trustscf.iot.telemetry"),
                env.getOrDefault("KAFKA_GROUP_ID", trustscfEnv + ".trustscf-flink-iot-batch"),
                required(env, "CLICKHOUSE_URL"),
                env.getOrDefault("CLICKHOUSE_USER", "default"),
                env.getOrDefault("CLICKHOUSE_PASSWORD", ""),
                env.getOrDefault("CLICKHOUSE_DATABASE", "trustscf"),
                env.getOrDefault("CLICKHOUSE_RAW_TABLE", "iot_telemetry_raw"),
                env.getOrDefault("CLICKHOUSE_BATCH_TABLE", "iot_batch_anchor"),
                s3FromEnv(env),
                ledgerFromEnv(env),
                Duration.parse(env.getOrDefault("ANCHOR_WINDOW", "PT10M")),
                Duration.parse(env.getOrDefault("WATERMARK_OUT_OF_ORDERNESS", "PT2M")),
                Duration.parse(env.getOrDefault("SOURCE_IDLENESS", "PT1M")),
                Long.parseLong(env.getOrDefault("CHECKPOINT_INTERVAL_MS", "10000")));
    }

    /** Shared with the verifier: {@code S3_ENDPOINT}, {@code S3_REGION}, {@code S3_BUCKET}, {@code S3_ACCESS_KEY}, {@code S3_SECRET_KEY}. */
    static S3ObjectStore.Config s3FromEnv(Map<String, String> env) {
        return new S3ObjectStore.Config(
                required(env, "S3_ENDPOINT"),
                env.getOrDefault("S3_REGION", "us-east-1"),
                env.getOrDefault("S3_BUCKET", "trustscf-iot"),
                required(env, "S3_ACCESS_KEY"),
                required(env, "S3_SECRET_KEY"));
    }

    /** Shared with the verifier: {@code TRUSTSCF_LEDGER_URL}. */
    static HttpLedgerClient.Config ledgerFromEnv(Map<String, String> env) {
        return HttpLedgerClient.Config.of(required(env, "TRUSTSCF_LEDGER_URL"));
    }

    static String required(Map<String, String> env, String name) {
        String value = env.get(name);
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("Missing environment variable " + name);
        }
        return value;
    }

    @Override
    public String toString() {
        return "JobConfig[env=" + env + ", kafka=" + kafkaBootstrapServers + ", topic=" + kafkaTopic
                + ", group=" + kafkaGroupId + ", clickhouse=" + clickhouseUrl + ", user=" + clickhouseUser
                + ", password=***, tables=" + clickhouseDatabase + ".{" + clickhouseRawTable + ","
                + clickhouseBatchTable + "}, " + s3 + ", ledger=" + ledger.baseUrl() + ", window=" + window
                + ", outOfOrderness=" + outOfOrderness + ", idleness=" + idleness
                + ", checkpointIntervalMs=" + checkpointIntervalMs + "]";
    }
}
