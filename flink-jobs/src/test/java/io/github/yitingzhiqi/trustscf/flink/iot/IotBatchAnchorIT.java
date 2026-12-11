package io.github.yitingzhiqi.trustscf.flink.iot;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.function.BooleanSupplier;
import org.apache.flink.api.common.JobStatus;
import org.apache.flink.core.execution.JobClient;
import org.apache.flink.streaming.api.environment.StreamExecutionEnvironment;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.clickhouse.ClickHouseContainer;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.Transferable;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.kafka.KafkaContainer;

/**
 * T104 acceptance on real Kafka, ClickHouse and SeaweedFS (Testcontainers; remote, CI or a cloud session
 * only, AGENTS.md 5.1). The ledger is an in-process HTTP server with the documented anchor semantics
 * ({@link StubLedgerServer}) unless {@code IT_LEDGER_URL} points at a running ledger service, for example
 * {@code make dev-run S=ledger} (docs/iot/merkle-batches.md); every assertion goes through the ledger's
 * HTTP API, so both runs check the same things.
 */
@Testcontainers
class IotBatchAnchorIT {

    private static final String PASSWORD = "it-only-password";
    private static final String S3_ACCESS = "it-access";
    private static final String S3_SECRET = "it-only-secret";
    private static final String ENV = "it";
    private static final String TOPIC = ENV + ".trustscf.iot.telemetry";
    private static final Instant T0 = Instant.parse("2026-12-09T08:00:00Z");

    // Same versions as the T007 spike IT and the remote dependencies (deploy/compose/compose.yml).
    @Container
    static final KafkaContainer KAFKA = new KafkaContainer("apache/kafka:4.3.2");

    @Container
    static final ClickHouseContainer CLICKHOUSE = new ClickHouseContainer("clickhouse/clickhouse-server:26.8.59.11")
            .withDatabaseName("trustscf")
            .withPassword(PASSWORD);

    @Container
    static final GenericContainer<?> SEAWEEDFS = new GenericContainer<>("chrislusf/seaweedfs:4.57")
            .withCopyToContainer(Transferable.of("{\"identities\":[{\"name\":\"it\",\"credentials\":[{\"accessKey\":\""
                    + S3_ACCESS + "\",\"secretKey\":\"" + S3_SECRET + "\"}],\"actions\":[\"Admin\",\"Read\",\"Write\","
                    + "\"List\",\"Tagging\"]}]}"), "/etc/seaweedfs/s3.json")
            .withCommand("server", "-dir=/data", "-master.volumeSizeLimitMB=64", "-volume.max=0", "-s3",
                    "-s3.port=8333", "-s3.config=/etc/seaweedfs/s3.json")
            .withExposedPorts(8333)
            .waitingFor(Wait.forLogMessage(".*Starting S3 API Server.*", 1)
                    .withStartupTimeout(Duration.ofMinutes(2)));

    private static StubLedgerServer stub;
    private static String ledgerUrl;
    /** Unique per run, so a long-lived real ledger never sees the same key twice. */
    private static final String BATCH = "BATCH-" + Long.toString(System.currentTimeMillis(), 36);
    private static final String ANCHOR_KEY = "IOT:it:" + BATCH + ":20261209T0800Z";
    private static final String OBJECT_KEY = "iot-batches/it/" + BATCH + "/20261209T0800Z.ndjson";

    private final HttpClient http = HttpClient.newHttpClient();
    private final HttpLedgerClient ledger = new HttpLedgerClient(HttpLedgerClient.Config.of(ledgerUrl));

    @BeforeAll
    static void startLedger() throws Exception {
        String external = System.getenv("IT_LEDGER_URL");
        if (external == null || external.isBlank()) {
            stub = new StubLedgerServer();
            ledgerUrl = stub.url();
        } else {
            ledgerUrl = external;
        }
    }

    @AfterAll
    static void stopLedger() {
        if (stub != null) {
            stub.close();
        }
    }

    @Test
    void anchorsBatchRootsStoresOriginalsAndDetectsTampering() throws Exception {
        query(Files.readString(Path.of("src/main/resources/clickhouse/iot_telemetry_raw.sql")));
        query(Files.readString(Path.of("src/main/resources/clickhouse/iot_batch_anchor.sql")));
        try (Admin admin = admin()) {
            admin.createTopics(List.of(new NewTopic(TOPIC, 3, (short) 1))).all().get();
        }

        // Window 08:00-08:10: 3 devices x 30 readings, one of them re-delivered, one poisoned record.
        // A late reading is sent only once the window has fired: lateness depends on when the watermark
        // moves, so a reading read in the same burst as the window's last ones may still count (ADR-0012).
        // Device n sits on partition n - 1. Partitions 0 and 1 first, each followed by a reading 20 minutes
        // later; partition 2 arrives only after the job has read them.
        try (var producer = producer()) {
            for (int d = 1; d <= 2; d++) {
                sendWindow(producer, d);
            }
            send(producer, Readings.payload("DEV-000001", BATCH, 5, T0.plusSeconds(5 * 15L + 1), 5.0));
            producer.send(new ProducerRecord<>(TOPIC, 0, "DEV-000001", "not json"));
            producer.flush();
        }

        JobClient job = start("it-group-1");
        String root;
        try {
            // Partitions 0 and 1 are at 08:20, partition 2 has nothing yet: per-partition watermarks keep the
            // window open. A single watermark over all partitions would have closed it without device 3.
            Thread.sleep(5_000);
            assertThat(count("SELECT count() FROM iot_batch_anchor")).isZero();
            try (var producer = producer()) {
                sendWindow(producer, 3);
            }
            await(() -> count("SELECT count() FROM iot_batch_anchor") >= 1);
            root = query("SELECT merkle_root FROM iot_batch_anchor FINAL WHERE batch_id = '" + BATCH + "'").strip();
            await(() -> count("SELECT count() FROM iot_telemetry_raw FINAL") == 93);
            assertThat(job.getJobStatus().get()).isEqualTo(JobStatus.RUNNING);
        } finally {
            job.cancel().get();
        }

        assertThat(query("SELECT leaf_count, device_count, duplicate_count, excursion_count, anchor_status,"
                + " merkle_root, object_key FROM iot_batch_anchor FINAL WHERE batch_id = '" + BATCH + "'"
                + " AND window_start = '2026-12-09 08:00:00' FORMAT TSV").strip())
                .isEqualTo("90\t3\t1\t1\tSUCCEEDED\t" + root + "\t" + OBJECT_KEY);
        assertThat(ledger.verify(ANCHOR_KEY, root).status()).isEqualTo(LedgerClient.VerifyOutcome.Status.MATCH);

        try (S3ObjectStore store = S3ObjectStore.open(s3Config())) {
            BatchVerifier verifier = new BatchVerifier(ENV, store, ledger);
            BatchVerifier.Report report = verifier.verify(BATCH, T0.toEpochMilli(), 600_000);
            assertThat(report.status()).isEqualTo(BatchVerifier.Status.MATCH);
            assertThat(report.readings()).isEqualTo(90);

            // Restart without state and a new consumer group: everything is read and recomputed again.
            JobClient again = start("it-group-2");
            try {
                await(() -> count("SELECT count() FROM iot_batch_anchor") >= 2);
                // Arrives after its window fired: kept in the raw table, in no Merkle batch.
                try (var producer = producer()) {
                    send(producer, Readings.payload("DEV-000004", BATCH, 1, T0.plusSeconds(60), 4.0));
                }
                await(() -> count("SELECT count() FROM iot_telemetry_raw FINAL WHERE device_id = 'DEV-000004'") == 1);
            } finally {
                again.cancel().get();
            }
            assertThat(ledger.verify(ANCHOR_KEY, root).status()).isEqualTo(LedgerClient.VerifyOutcome.Status.MATCH);
            assertThat(query("SELECT DISTINCT anchor_status, merkle_root, leaf_count FROM iot_batch_anchor FORMAT TSV")
                    .strip()).as("the recomputed window is identical and the replay idempotent")
                    .isEqualTo("SUCCEEDED\t" + root + "\t90");
            assertThat(verifier.verify(BATCH, T0.toEpochMilli(), 600_000).status())
                    .as("the late reading did not change the stored original").isEqualTo(BatchVerifier.Status.MATCH);

            // Tamper with one reading in the stored original.
            String objectKey = OBJECT_KEY;
            String file = new String(store.get(objectKey).orElseThrow(), StandardCharsets.UTF_8);
            String line = file.lines().skip(40).findFirst().orElseThrow();
            String payload = new String(Base64.getDecoder().decode(
                    Readings.MAPPER.readTree(line).get("rawPayload").asText()), StandardCharsets.UTF_8);
            String forged = payload.replaceFirst("\"temperature\":[0-9.]+", "\"temperature\":3.00");
            assertThat(forged).isNotEqualTo(payload);
            store.put(objectKey, file.replace(b64(payload), b64(forged)).getBytes(StandardCharsets.UTF_8));

            assertThat(verifier.verify(BATCH, T0.toEpochMilli(), 600_000).status())
                    .isEqualTo(BatchVerifier.Status.MISMATCH);
        }
    }

    @Test
    void anchorsFinalWindowWithoutAnyLaterReadingsAndVerifierMatches() throws Exception {
        String batch = BATCH + "-end";
        String topic = TOPIC + ".transport-end";
        String rawTable = "transport_end_raw";
        String batchTable = "transport_end_anchor";
        query(Files.readString(Path.of("src/main/resources/clickhouse/iot_telemetry_raw.sql"))
                .replace("CREATE TABLE IF NOT EXISTS iot_telemetry_raw", "CREATE TABLE IF NOT EXISTS " + rawTable));
        query(Files.readString(Path.of("src/main/resources/clickhouse/iot_batch_anchor.sql"))
                .replace("CREATE TABLE IF NOT EXISTS iot_batch_anchor", "CREATE TABLE IF NOT EXISTS " + batchTable));
        try (Admin admin = admin()) {
            admin.createTopics(List.of(new NewTopic(topic, 3, (short) 1))).all().get();
        }
        Map<String, String> env = new HashMap<>(environment("it-end-group"));
        env.put("KAFKA_TOPIC", topic);
        env.put("CLICKHOUSE_RAW_TABLE", rawTable);
        env.put("CLICKHOUSE_BATCH_TABLE", batchTable);

        JobClient job = start("it-end-group", env);
        try (var producer = producer()) {
            for (int d = 1; d <= 2; d++) {
                send(producer, topic, Readings.payload("DEV-00000" + d, batch, 1, T0.plusSeconds(20 + d), 4.0));
            }
            producer.flush();
            await(() -> count("SELECT count() FROM " + rawTable + " FINAL") == 2);
            assertThat(count("SELECT count() FROM " + batchTable + " FINAL")).isZero();

            for (int d = 1; d <= 2; d++) {
                send(producer, topic, Readings.endPayload("DEV-00000" + d, batch, 2, T0.plusSeconds(30 + d), 4.1));
            }
            producer.flush();
            await(() -> count("SELECT count() FROM " + batchTable + " FINAL") == 1);
            String root = query("SELECT merkle_root FROM " + batchTable + " FINAL").strip();
            assertThat(query("SELECT leaf_count, device_count, anchor_status FROM " + batchTable + " FINAL FORMAT TSV")
                    .strip()).isEqualTo("4\t2\tSUCCEEDED");
            assertThat(ledger.verify("IOT:it:" + batch + ":20261209T0800Z", root).status())
                    .isEqualTo(LedgerClient.VerifyOutcome.Status.MATCH);

            try (var store = S3ObjectStore.open(s3Config())) {
                String key = "iot-batches/it/" + batch + "/20261209T0800Z.ndjson";
                String original = new String(store.get(key).orElseThrow(), StandardCharsets.UTF_8);
                assertThat(original.lines()).hasSize(4);
            }
            var output = new ByteArrayOutputStream();
            try (var print = new PrintStream(output, true, StandardCharsets.UTF_8)) {
                assertThat(VerifyBatchTool.run(new String[] {"--batch", batch, "--window", "20261209T0800Z"},
                        env, print, print)).isZero();
            }
            assertThat(output.toString(StandardCharsets.UTF_8)).contains("status:          MATCH");
        } finally {
            job.cancel().get();
        }
    }

    /** 30 readings of device {@code d} in 08:00-08:10, then one at 08:20 that moves its partition's watermark. */
    private static void sendWindow(KafkaProducer<String, String> producer, int d) {
        for (int seq = 1; seq <= 30; seq++) {
            send(producer, Readings.payload("DEV-00000" + d, BATCH, seq, T0.plusSeconds(seq * 15L + d),
                    seq == 30 && d == 1 ? 9.5 : 4.0 + d));
        }
        send(producer, Readings.payload("DEV-00000" + d, BATCH, 31, T0.plusSeconds(20 * 60), 4.0));
        producer.flush();
    }

    private JobClient start(String group) throws Exception {
        return start(group, environment(group));
    }

    private static Map<String, String> environment(String group) {
        Map<String, String> env = new HashMap<>();
        env.put("TRUSTSCF_ENV", ENV);
        env.put("KAFKA_BOOTSTRAP_SERVERS", KAFKA.getBootstrapServers());
        env.put("KAFKA_GROUP_ID", group);
        env.put("CLICKHOUSE_URL", "http://" + CLICKHOUSE.getHost() + ":" + CLICKHOUSE.getMappedPort(8123));
        env.put("CLICKHOUSE_USER", CLICKHOUSE.getUsername());
        env.put("CLICKHOUSE_PASSWORD", PASSWORD);
        env.put("S3_ENDPOINT", s3Config().endpoint());
        env.put("S3_ACCESS_KEY", S3_ACCESS);
        env.put("S3_SECRET_KEY", S3_SECRET);
        env.put("TRUSTSCF_LEDGER_URL", ledgerUrl);
        env.put("CHECKPOINT_INTERVAL_MS", "1000");
        return env;
    }

    private static JobClient start(String group, Map<String, String> env) throws Exception {
        JobConfig config = JobConfig.fromEnv(env);
        StreamExecutionEnvironment flink = StreamExecutionEnvironment.createLocalEnvironment(1);
        IotBatchAnchorJob.build(flink, config, S3ObjectStore.factory(config.s3()),
                HttpLedgerClient.factory(config.ledger()), true);
        return flink.executeAsync("t104-it-" + group);
    }

    private static S3ObjectStore.Config s3Config() {
        return new S3ObjectStore.Config("http://" + SEAWEEDFS.getHost() + ":" + SEAWEEDFS.getMappedPort(8333),
                "us-east-1", "trustscf-iot", S3_ACCESS, S3_SECRET);
    }

    private static KafkaProducer<String, String> producer() {
        Properties props = new Properties();
        props.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers());
        props.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
        props.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
        return new KafkaProducer<>(props);
    }

    /** Key = deviceId as iot-ingest writes it; DEV-00000n goes to partition n - 1 (mod 3). */
    private static void send(KafkaProducer<String, String> producer, String payload) {
        send(producer, TOPIC, payload);
    }

    private static void send(KafkaProducer<String, String> producer, String topic, String payload) {
        String deviceId = payload.substring(13, payload.indexOf('"', 13));
        int partition = (Integer.parseInt(deviceId.substring(deviceId.length() - 1)) - 1) % 3;
        producer.send(new ProducerRecord<>(topic, partition, deviceId, Readings.envelope(payload)));
    }

    private static Admin admin() {
        return Admin.create(Map.of(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers()));
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(120).toNanos();
        while (!condition.getAsBoolean()) {
            assertThat(System.nanoTime()).as("condition not met within 120 s").isLessThan(deadline);
            Thread.sleep(500);
        }
    }

    private long count(String sql) {
        try {
            return Long.parseLong(query(sql).strip());
        } catch (Exception e) {
            throw new IllegalStateException(e);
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

    private static String b64(String s) {
        return Base64.getEncoder().encodeToString(s.getBytes(StandardCharsets.UTF_8));
    }
}
