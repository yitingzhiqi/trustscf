package io.github.yitingzhiqi.trustscf.flink.spike;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.apache.flink.api.common.JobStatus;
import org.apache.flink.core.execution.JobClient;
import org.apache.flink.streaming.api.environment.StreamExecutionEnvironment;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.admin.OffsetSpec;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.Test;
import org.testcontainers.clickhouse.ClickHouseContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.kafka.KafkaContainer;

/**
 * T007 acceptance: the minimal job consumes Kafka and writes ClickHouse, on JDK 21.
 * Containers start through Testcontainers, so this runs in the remote/CI environment only
 * ({@code make test-integration-flink}), never on a laptop (AGENTS.md 5.1).
 */
@Testcontainers
class KafkaToClickHouseIT {

    private static final String PASSWORD = "it-only-password";
    private static final String TOPIC = "iot.telemetry.raw";
    private static final String GROUP = "it-flink-telemetry";
    /** One partition: every record, including the duplicate and the poisoned one, is ordered. */
    private static final TopicPartition PARTITION = new TopicPartition(TOPIC, 0);

    // Same versions as the remote dependencies (deploy/compose/compose.yml, T005).
    @Container
    static final KafkaContainer KAFKA = new KafkaContainer("apache/kafka:4.3.2");

    @Container
    static final ClickHouseContainer CLICKHOUSE = new ClickHouseContainer("clickhouse/clickhouse-server:26.8.59.11")
            .withDatabaseName("trustscf")
            .withPassword(PASSWORD);

    private final HttpClient http = HttpClient.newHttpClient();

    @Test
    void consumesKafkaAndWritesClickHouseIdempotently() throws Exception {
        String ddl = Files.readString(Path.of("src/main/resources/clickhouse/iot_telemetry_raw.sql"));
        query(ddl);

        Properties props = new Properties();
        props.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers());
        props.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
        props.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
        try (Admin admin = admin()) {
            admin.createTopics(List.of(new NewTopic(TOPIC, 1, (short) 1))).all().get();
        }
        try (var producer = new KafkaProducer<String, String>(props)) {
            for (int i = 0; i < 100; i++) {
                String value = TelemetryParserTest.json("E-" + i, "DEV-" + (i % 5), 1765134000000L + i, 4.0, 80);
                producer.send(new ProducerRecord<>(TOPIC, 0, "DEV-" + (i % 5), value));
            }
            // A re-delivered record and a poisoned one: the first must collapse, the second be dropped.
            producer.send(new ProducerRecord<>(TOPIC, 0, "DEV-0",
                    TelemetryParserTest.json("E-0", "DEV-0", 1765134000000L, 4.0, 80)));
            producer.send(new ProducerRecord<>(TOPIC, 0, "DEV-0", "not json"));
            producer.flush();
        }
        long endOffset;
        try (Admin admin = admin()) {
            endOffset = admin.listOffsets(Map.of(PARTITION, OffsetSpec.latest())).partitionResult(PARTITION)
                    .get().offset();
        }
        assertThat(endOffset).as("100 events + duplicate + poisoned").isEqualTo(102);

        JobConfig config = JobConfig.fromEnv(Map.of(
                "KAFKA_BOOTSTRAP_SERVERS", KAFKA.getBootstrapServers(),
                "CLICKHOUSE_URL", "http://" + CLICKHOUSE.getHost() + ":" + CLICKHOUSE.getMappedPort(8123),
                "CLICKHOUSE_USER", CLICKHOUSE.getUsername(),
                "CLICKHOUSE_PASSWORD", PASSWORD,
                "KAFKA_GROUP_ID", GROUP,
                "CHECKPOINT_INTERVAL_MS", "1000"));
        StreamExecutionEnvironment env = StreamExecutionEnvironment.createLocalEnvironment(1);
        IotTelemetryJob.build(env, config);
        JobClient job = env.executeAsync("t007-it");
        try {
            // The source commits offsets only when a checkpoint completes, and an at-least-once
            // checkpoint completes only after the ClickHouse sink flushed everything before it.
            // So a committed offset at the end of the partition proves that ALL input, including
            // the duplicate and the poisoned record behind the 100 events, was consumed and written.
            long deadline = System.nanoTime() + Duration.ofSeconds(120).toNanos();
            long committed = -1;
            while (System.nanoTime() < deadline && committed < endOffset) {
                committed = committedOffset();
                Thread.sleep(500);
            }
            assertThat(committed).as("checkpointed offset covers every record").isEqualTo(endOffset);
            assertThat(job.getJobStatus().get()).as("poisoned record must not fail the job")
                    .isEqualTo(JobStatus.RUNNING);

            assertThat(query("SELECT count() FROM iot_telemetry_raw FINAL").strip())
                    .as("duplicate collapses to one row").isEqualTo("100");
            assertThat(query("SELECT uniqExact(event_id) FROM iot_telemetry_raw").strip()).isEqualTo("100");
            assertThat(query("SELECT count() FROM iot_telemetry_raw FINAL WHERE event_id = 'E-0'").strip())
                    .isEqualTo("1");
            assertThat(query("SELECT uniqExact(device_id) FROM iot_telemetry_raw").strip()).isEqualTo("5");
        } finally {
            job.cancel().get();
        }
    }

    private static Admin admin() {
        return Admin.create(Map.of(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers()));
    }

    private static long committedOffset() throws Exception {
        try (Admin admin = admin()) {
            Map<TopicPartition, OffsetAndMetadata> offsets =
                    admin.listConsumerGroupOffsets(GROUP).partitionsToOffsetAndMetadata().get();
            OffsetAndMetadata offset = offsets.get(PARTITION);
            return offset == null ? -1 : offset.offset();
        }
    }

    private String query(String sql) throws Exception {
        String url = "http://" + CLICKHOUSE.getHost() + ":" + CLICKHOUSE.getMappedPort(8123)
                + "/?database=trustscf&query=" + URLEncoder.encode(sql, StandardCharsets.UTF_8);
        String auth = Base64.getEncoder().encodeToString(
                (CLICKHOUSE.getUsername() + ":" + PASSWORD).getBytes(StandardCharsets.UTF_8));
        HttpResponse<String> response = http.send(
                HttpRequest.newBuilder(URI.create(url)).header("Authorization", "Basic " + auth)
                        .POST(HttpRequest.BodyPublishers.noBody()).build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return response.body();
    }
}
