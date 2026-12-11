package io.github.yitingzhiqi.trustscf.scf;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.yitingzhiqi.trustscf.reconcile.api.DocumentHashing;
import io.github.yitingzhiqi.trustscf.reconcile.api.ReconDocument;
import io.github.yitingzhiqi.trustscf.scf.event.EventDispatcher;
import io.github.yitingzhiqi.trustscf.scf.event.EventOutboxMessage;
import io.github.yitingzhiqi.trustscf.scf.event.EventOutboxRepository;
import io.github.yitingzhiqi.trustscf.scf.events.OrderEvent;
import io.github.yitingzhiqi.trustscf.scf.events.OrderEventDocuments;
import io.github.yitingzhiqi.trustscf.scf.events.ReceivableStateChangedEvent;
import io.github.yitingzhiqi.trustscf.scf.outbox.LedgerOutboxRepository;
import io.github.yitingzhiqi.trustscf.scf.outbox.OutboxMessage;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.kafka.KafkaContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * T111 on real MySQL and Kafka: the business transaction writes the event (and, for an order with a batch,
 * the anchor of its reconciliation document); the dispatcher publishes afterwards. The background
 * publisher is off so each test decides when publishing runs, and time is a {@link MutableClock}.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "trustscf.scf.outbox.enabled=false",
        "trustscf.scf.events.enabled=false",
        "trustscf.scf.events.env=it",
        "trustscf.scf.events.initial-backoff=2s",
        "trustscf.scf.events.send-timeout=12s"})
@Import({TestContainersConfig.class, KafkaContainerConfig.class, ScfEventsIT.Clocks.class})
class ScfEventsIT {

    @TestConfiguration(proxyBeanMethods = false)
    static class Clocks {
        @Bean
        @Primary
        MutableClock mutableClock() {
            return new MutableClock();
        }
    }

    private static final String ORDER_TOPIC = "it.trustscf.scf.order-events";
    private static final String RECEIVABLE_TOPIC = "it.trustscf.scf.receivable-state-changed";
    private static final String[] BUYER = {"BUYER-001", "BUYER"};
    private static final String[] SUPPLIER = {"SUPPLIER-001", "SUPPLIER"};
    private static final FakeLedger LEDGER = new FakeLedger();

    @DynamicPropertySource
    static void ledger(DynamicPropertyRegistry registry) {
        registry.add("trustscf.scf.ledger.base-url", LEDGER::baseUrl);
    }

    @AfterAll
    static void stopLedger() {
        LEDGER.close();
    }

    @LocalServerPort
    int port;

    @Autowired
    MutableClock clock;

    @Autowired
    EventDispatcher dispatcher;

    @Autowired
    EventOutboxRepository events;

    @Autowired
    LedgerOutboxRepository ledgerOutbox;

    @Autowired
    KafkaContainer kafka;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    JsonMapper json;

    private final HttpClient http = HttpClient.newHttpClient();

    @BeforeEach
    void clean() {
        jdbc.sql("DELETE FROM event_outbox").update();
    }

    @Test
    void anOrdersEventsReachKafkaInOrderAndItsDocumentsAreAnchored() throws Exception {
        String placeKey = newId();
        JsonNode order = place(placeKey, "BATCH-IT-1");
        assertThat(order.path("batchNo").asString()).isEqualTo("BATCH-IT-1");
        String orderId = order.path("id").asString();
        String orderNo = order.path("orderNo").asString();
        // A replayed request answers from the command log and records no second event.
        assertThat(send(BUYER, "POST", "/api/scf/orders", placeKey, orderBody("BATCH-IT-1")).statusCode())
                .isEqualTo(200);
        assertThat(send(SUPPLIER, "POST", "/api/scf/orders/" + orderId + "/shipment", newId(), null).statusCode())
                .isEqualTo(200);
        var received = send(BUYER, "POST", "/api/scf/orders/" + orderId + "/receipt", newId(),
                "{\"receivedQuantity\":95}");
        assertThat(received.statusCode()).as(received.body()).isEqualTo(200);
        String receivableNo = json.readTree(received.body()).path("receivable").path("receivableNo").asString();

        // Committed but not yet published: nothing reaches Kafka inside the business request.
        assertThat(events.findByTopic(ORDER_TOPIC)).extracting(EventOutboxMessage::status)
                .containsExactly(EventOutboxMessage.Status.PENDING, EventOutboxMessage.Status.PENDING,
                        EventOutboxMessage.Status.PENDING);

        drain();

        List<ConsumerRecord<String, String>> orderRecords = consume(ORDER_TOPIC, orderNo, 3);
        List<OrderEvent> orderEvents = new ArrayList<>();
        for (ConsumerRecord<String, String> r : orderRecords) {
            OrderEvent e = json.readValue(r.value(), OrderEvent.class);
            assertThat(new String(r.headers().lastHeader("eventId").value(), StandardCharsets.UTF_8))
                    .isEqualTo(e.eventId());
            orderEvents.add(e);
        }
        assertThat(orderEvents).extracting(OrderEvent::type).containsExactly(OrderEvent.Type.ORDER_PLACED,
                OrderEvent.Type.ORDER_SHIPPED, OrderEvent.Type.GOODS_RECEIVED);
        assertThat(orderEvents).extracting(OrderEvent::batchNo).containsOnly("BATCH-IT-1");
        assertThat(orderEvents.get(2).receipt().receivedQuantity()).isEqualTo(95);
        assertThat(orderEvents.get(2).receipt().receivableNo()).isEqualTo(receivableNo);

        var receivableRecords = consume(RECEIVABLE_TOPIC, receivableNo, 1);
        var created = json.readValue(receivableRecords.getFirst().value(), ReceivableStateChangedEvent.class);
        assertThat(created.fromStatus()).isNull();
        assertThat(created.toStatus()).isEqualTo("CREATED");
        assertThat(created.batchNo()).isEqualTo("BATCH-IT-1");

        // scf-core anchored exactly the documents reconcile will build from these events.
        for (OrderEvent e : List.of(orderEvents.get(0), orderEvents.get(2))) {
            ReconDocument d = OrderEventDocuments.toDocument(e).orElseThrow();
            List<OutboxMessage> anchors = ledgerOutbox.findByBusinessKey(d.businessKey());
            assertThat(anchors).hasSize(1);
            assertThat(anchors.getFirst().deliveryType()).isEqualTo(OutboxMessage.DeliveryType.ANCHOR);
            assertThat(anchors.getFirst().anchorHash()).isEqualTo(DocumentHashing.hash(d));
        }
        assertThat(events.findByTopic(ORDER_TOPIC)).extracting(EventOutboxMessage::status)
                .containsOnly(EventOutboxMessage.Status.PUBLISHED);
    }

    @Test
    void anOrderWithoutBatchIsPublishedButAnchorsNothing() throws Exception {
        JsonNode order = place(newId(), null);
        assertThat(order.has("batchNo") && !order.path("batchNo").isNull()).isFalse();

        drain();

        var records = consume(ORDER_TOPIC, order.path("orderNo").asString(), 1);
        assertThat(json.readValue(records.getFirst().value(), OrderEvent.class).batchNo()).isNull();
        assertThat(jdbc.sql("SELECT COUNT(*) FROM ledger_outbox WHERE business_key LIKE :key")
                .param("key", "recon:%:" + order.path("orderNo").asString()).query(Long.class).single()).isZero();
    }

    @Test
    void aBatchNumberOutsideTheSharedAlphabetIsRejected() throws Exception {
        long before = jdbc.sql("SELECT COUNT(*) FROM purchase_order").query(Long.class).single();
        for (String bad : List.of("BATCH:1", "BATCH.1", "B".repeat(41), "-B")) {
            var response = send(BUYER, "POST", "/api/scf/orders", newId(), orderBody(bad));
            assertThat(response.statusCode()).as(bad).isEqualTo(400);
            assertThat(response.body()).contains("COMMON.VALIDATION_FAILED");
        }
        assertThat(jdbc.sql("SELECT COUNT(*) FROM purchase_order").query(Long.class).single()).isEqualTo(before);
        assertThat(events.findByTopic(ORDER_TOPIC)).isEmpty();
    }

    @Test
    void aBrokerOutageDelaysEventsButNeverTheBusinessRequest() throws Exception {
        var docker = kafka.getDockerClient();
        docker.pauseContainerCmd(kafka.getContainerId()).exec();
        JsonNode order;
        try {
            order = place(newId(), "BATCH-IT-2"); // succeeds: Kafka is not on the request path
            assertThat(dispatcher.dispatchDue(10)).isEqualTo(1);
            EventOutboxMessage row = events.findByTopic(ORDER_TOPIC).getFirst();
            assertThat(row.status()).isEqualTo(EventOutboxMessage.Status.PENDING);
            assertThat(row.attempts()).isEqualTo(1);
            assertThat(row.nextAttemptAt()).isEqualTo(clock.instant().plusSeconds(2));
        } finally {
            docker.unpauseContainerCmd(kafka.getContainerId()).exec();
        }

        assertThat(dispatcher.dispatchDue(10)).as("not due before the backoff").isZero();
        clock.advance(Duration.ofSeconds(2));
        drain();

        var records = consume(ORDER_TOPIC, order.path("orderNo").asString(), 1);
        assertThat(json.readValue(records.getFirst().value(), OrderEvent.class).type())
                .isEqualTo(OrderEvent.Type.ORDER_PLACED);
        assertThat(events.findByTopic(ORDER_TOPIC).getFirst().status()).isEqualTo(EventOutboxMessage.Status.PUBLISHED);
    }

    // ---------------------------------------------------------------- helpers

    /** Runs the dispatcher until nothing more is due (a key's next event is due once its predecessor is out). */
    private void drain() {
        for (int i = 0; i < 20 && dispatcher.dispatchDue(50) > 0; i++) {
            // keep going
        }
    }

    /** Reads the topic from the start and returns the records of one key, waiting until {@code count} arrived. */
    private List<ConsumerRecord<String, String>> consume(String topic, String key, int count) {
        Map<String, Object> config = Map.of(
                ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, kafka.getBootstrapServers(),
                ConsumerConfig.GROUP_ID_CONFIG, "it-" + newId(),
                ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest",
                ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class,
                ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        List<ConsumerRecord<String, String>> found = new ArrayList<>();
        try (var consumer = new KafkaConsumer<String, String>(config)) {
            consumer.subscribe(List.of(topic));
            long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
            while (found.size() < count && System.nanoTime() < deadline) {
                for (ConsumerRecord<String, String> r : consumer.poll(Duration.ofMillis(500))) {
                    if (key.equals(r.key())) {
                        found.add(r);
                    }
                }
            }
        }
        assertThat(found).as("records of %s on %s", key, topic).hasSize(count);
        return found;
    }

    private JsonNode place(String key, String batchNo) throws Exception {
        var placed = send(BUYER, "POST", "/api/scf/orders", key, orderBody(batchNo));
        assertThat(placed.statusCode()).as(placed.body()).isEqualTo(201);
        return json.readTree(placed.body());
    }

    private static String orderBody(String batchNo) {
        return """
                {"buyerId":"BUYER-001","supplierId":"SUPPLIER-001","sku":"SKU-FRUIT","quantity":100,"unitPrice":12.50%s}"""
                .formatted(batchNo == null ? "" : ",\"batchNo\":\"" + batchNo + "\"");
    }

    private HttpResponse<String> send(String[] caller, String method, String path, String requestId, String body)
            throws Exception {
        var builder = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(body))
                .header("Content-Type", "application/json")
                .header("X-Caller-Id", caller[0])
                .header("X-Caller-Roles", caller[1]);
        if (requestId != null) {
            builder.header("Idempotency-Key", requestId);
        }
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static String newId() {
        return UUID.randomUUID().toString();
    }
}
