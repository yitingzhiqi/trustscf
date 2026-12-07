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
import java.util.Map;
import java.util.Properties;
import org.apache.flink.core.execution.JobClient;
import org.apache.flink.streaming.api.environment.StreamExecutionEnvironment;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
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

    @Container
    static final KafkaContainer KAFKA = new KafkaContainer("apache/kafka:4.1.1");

    @Container
    static final ClickHouseContainer CLICKHOUSE = new ClickHouseContainer("clickhouse/clickhouse-server:25.8")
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
        try (var producer = new KafkaProducer<String, String>(props)) {
            for (int i = 0; i < 100; i++) {
                String value = TelemetryParserTest.json("E-" + i, "DEV-" + (i % 5), 1765134000000L + i, 4.0, 80);
                producer.send(new ProducerRecord<>("iot.telemetry.raw", "DEV-" + (i % 5), value));
            }
            // A re-delivered record and a poisoned one: the first must collapse, the second be dropped.
            producer.send(new ProducerRecord<>("iot.telemetry.raw", "DEV-0",
                    TelemetryParserTest.json("E-0", "DEV-0", 1765134000000L, 4.0, 80)));
            producer.send(new ProducerRecord<>("iot.telemetry.raw", "DEV-0", "not json"));
        }

        JobConfig config = JobConfig.fromEnv(Map.of(
                "KAFKA_BOOTSTRAP_SERVERS", KAFKA.getBootstrapServers(),
                "CLICKHOUSE_URL", "http://" + CLICKHOUSE.getHost() + ":" + CLICKHOUSE.getMappedPort(8123),
                "CLICKHOUSE_USER", CLICKHOUSE.getUsername(),
                "CLICKHOUSE_PASSWORD", PASSWORD,
                "CHECKPOINT_INTERVAL_MS", "1000"));
        StreamExecutionEnvironment env = StreamExecutionEnvironment.createLocalEnvironment(1);
        IotTelemetryJob.build(env, config);
        JobClient job = env.executeAsync("t007-it");
        try {
            long deadline = System.nanoTime() + Duration.ofSeconds(90).toNanos();
            String count = "";
            while (System.nanoTime() < deadline) {
                count = query("SELECT count() FROM iot_telemetry_raw FINAL").strip();
                if ("100".equals(count)) {
                    break;
                }
                Thread.sleep(1_000);
            }
            assertThat(count).isEqualTo("100");
            assertThat(query("SELECT uniqExact(device_id) FROM iot_telemetry_raw").strip()).isEqualTo("5");
        } finally {
            job.cancel().get();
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
