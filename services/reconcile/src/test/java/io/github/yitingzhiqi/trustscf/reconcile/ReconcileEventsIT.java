package io.github.yitingzhiqi.trustscf.reconcile;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.yitingzhiqi.trustscf.reconcile.api.DocumentHashing;
import io.github.yitingzhiqi.trustscf.reconcile.api.ReconDocument;
import io.github.yitingzhiqi.trustscf.scf.events.OrderEvent;
import io.github.yitingzhiqi.trustscf.scf.events.OrderEventDocuments;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.client.RestClient;
import org.testcontainers.kafka.KafkaContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * T111 on real MySQL and Kafka: order events, published here the way scf-core does (shared types from
 * scf-core-api), become ORDER and RECEIPT documents that verify against the hash scf-core anchored.
 * Redeliveries store nothing new; a record that can never be processed is skipped without blocking the
 * records behind it.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "trustscf.reconcile.scf-events.env=it")
@Import({TestContainersConfig.class, KafkaContainerConfig.class})
class ReconcileEventsIT {

    private static final String TOPIC = "it.trustscf.scf.order-events";
    private static final Instant AT = Instant.parse("2026-12-11T08:00:00Z");
    private static final FakeLedger LEDGER = new FakeLedger();

    @DynamicPropertySource
    static void ledger(DynamicPropertyRegistry registry) {
        registry.add("trustscf.reconcile.ledger.base-url", LEDGER::baseUrl);
    }

    @AfterAll
    static void stopLedger() {
        LEDGER.close();
    }

    @LocalServerPort
    int port;

    @Autowired
    KafkaContainer kafka;

    @Autowired
    JsonMapper json;

    private RestClient http;

    @BeforeEach
    void setUp() {
        http = RestClient.builder().baseUrl("http://127.0.0.1:" + port)
                .defaultStatusHandler(status -> true, (request, response) -> { })
                .build();
    }

    @Test
    void orderEventsBecomeDocumentsThatMatchWhatScfCoreAnchored() {
        String batch = newBatch();
        OrderEvent placed = event(OrderEvent.Type.ORDER_PLACED, "PO-101", batch);
        OrderEvent received = event(OrderEvent.Type.GOODS_RECEIVED, "PO-101", batch);
        // What scf-core did in its business transaction: anchor both documents.
        for (OrderEvent e : new OrderEvent[] {placed, received}) {
            ReconDocument d = OrderEventDocuments.toDocument(e).orElseThrow();
            LEDGER.anchor(d.businessKey(), DocumentHashing.hash(d).toHex());
        }

        publish(placed, received);

        JsonNode docs = awaitDocuments(batch, 2);
        assertThat(docs).extracting(d -> d.get("docType").asString()).containsExactlyInAnyOrder("ORDER", "RECEIPT");
        assertThat(docs).extracting(d -> d.get("sourceParty").asString()).containsOnly("BUYER");

        for (String path : new String[] {"ORDER/PO-101", "RECEIPT/GR-101"}) {
            JsonNode verdict = http.get().uri("/api/reconcile/batches/{b}/documents/" + path + "/arbitration", batch)
                    .retrieve().body(JsonNode.class);
            assertThat(verdict.get("verdict").asString()).as(path).isEqualTo("AUTHENTIC");
            assertThat(verdict.get("documents").get(0).get("status").asString()).isEqualTo("MATCH");
        }

        // A run compares them (95 of 100 boxes received) and misses what scf-core does not issue: the invoice.
        JsonNode run = http.post().uri("/api/reconcile/batches/{b}/runs", batch).retrieve().body(JsonNode.class);
        assertThat(run.get("discrepancies")).extracting(d -> d.get("type").asString())
                .containsExactlyInAnyOrder("RECEIPT_QUANTITY_MISMATCH", "MISSING_INVOICE");
    }

    @Test
    void consumesAsTheEnvironmentsReconcileGroup() throws Exception {
        // Not the listener id: dev and CI sharing a broker must not split each other's partitions.
        try (var admin = AdminClient.create(Map.<String, Object>of(
                AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, kafka.getBootstrapServers()))) {
            assertThat(admin.listGroups().all().get()).extracting(g -> g.groupId()).contains("it.reconcile")
                    .doesNotContain("reconcile-scf-order-events");
        }
    }

    @Test
    void redeliveriesAndUnusableRecordsChangeNothingAndBlockNothing() {
        String batch = newBatch();
        String marker = newBatch();
        OrderEvent placed = event(OrderEvent.Type.ORDER_PLACED, "PO-201", batch);
        publish(placed);
        awaitDocuments(batch, 1);

        try (var producer = producer()) {
            send(producer, "PO-201", json.writeValueAsString(placed)); // redelivery: same event again
            send(producer, "PO-201", "{not json");
            send(producer, "PO-201", json.writeValueAsString(placed).replace("\"batchNo\":\"" + batch + "\"",
                    "\"batchNo\":\"BAD:BATCH\"")); // breaks the batch rule
            send(producer, "PO-201", json.writeValueAsString(placed).replace("\"schemaVersion\":1",
                    "\"schemaVersion\":2"));
            send(producer, "PO-201", json.writeValueAsString(event(OrderEvent.Type.ORDER_SHIPPED, "PO-201", batch)));
            send(producer, "PO-202", json.writeValueAsString(event(OrderEvent.Type.ORDER_PLACED, "PO-202", null)));
            // Same key, so the same partition: processed only after everything above.
            send(producer, "PO-201", json.writeValueAsString(event(OrderEvent.Type.ORDER_PLACED, "PO-203", marker)));
        }

        awaitDocuments(marker, 1);
        JsonNode docs = awaitDocuments(batch, 1);
        assertThat(docs).hasSize(1);
        assertThat(docs.get(0).get("docNo").asString()).isEqualTo("PO-201");
    }

    // ---------------------------------------------------------------- helpers

    private static OrderEvent event(OrderEvent.Type type, String orderNo, String batch) {
        String id = orderNo.substring(3);
        OrderEvent.Receipt receipt = type == OrderEvent.Type.GOODS_RECEIVED
                ? new OrderEvent.Receipt(id, "GR-" + id, 95, new BigDecimal("1187.50"), "9" + id, "RCV-9" + id)
                : null;
        return new OrderEvent(OrderEvent.SCHEMA_VERSION, "EVT-" + UUID.randomUUID(), type, AT, id, orderNo, batch,
                "BUYER-001", "SUPPLIER-001", "SKU-FRUIT", 100, new BigDecimal("12.50"), new BigDecimal("1250.00"), "CNY",
                type.name(), receipt);
    }

    private void publish(OrderEvent... events) {
        try (var producer = producer()) {
            for (OrderEvent e : events) {
                send(producer, e.orderNo(), json.writeValueAsString(e));
            }
        }
    }

    private static void send(KafkaProducer<String, String> producer, String key, String value) {
        try {
            producer.send(new ProducerRecord<>(TOPIC, key, value)).get();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private KafkaProducer<String, String> producer() {
        return new KafkaProducer<>(Map.of(
                ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, kafka.getBootstrapServers(),
                ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class,
                ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class));
    }

    /** Polls the documents of a batch until at least {@code count} are stored (30 s at most). */
    private JsonNode awaitDocuments(String batch, int count) {
        long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        JsonNode docs = null;
        while (System.nanoTime() < deadline) {
            docs = http.get().uri("/api/reconcile/batches/{b}/documents", batch).retrieve().body(JsonNode.class);
            JsonNode list = docs.has("documents") ? docs.get("documents") : docs;
            if (list.isArray() && list.size() >= count) {
                return list;
            }
            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        throw new AssertionError("batch " + batch + " did not reach " + count + " documents: " + docs);
    }

    private static String newBatch() {
        return "B-" + UUID.randomUUID().toString().substring(0, 8);
    }
}
