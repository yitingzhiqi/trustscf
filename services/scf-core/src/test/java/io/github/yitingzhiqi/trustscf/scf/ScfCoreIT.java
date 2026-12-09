package io.github.yitingzhiqi.trustscf.scf;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.yitingzhiqi.trustscf.scf.outbox.LedgerClient;
import io.github.yitingzhiqi.trustscf.scf.outbox.LedgerOutboxRepository;
import io.github.yitingzhiqi.trustscf.scf.outbox.OutboxDispatcher;
import io.github.yitingzhiqi.trustscf.scf.outbox.OutboxMessage;
import io.github.yitingzhiqi.trustscf.scf.outbox.OutboxMessage.Status;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.mysql.MySQLContainer;

/**
 * The whole service on a real MySQL 8.4, against a {@link FakeLedger}. The background dispatcher is
 * off so each test decides when delivery runs, and time is a {@link MutableClock}, so backoff and
 * lease expiry are checked without sleeping. Covers T105's acceptance criteria: optimistic locking
 * under real concurrency, request-id idempotency, ledger outage, and a process that dies after the
 * commit but before (or during) delivery.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "trustscf.scf.outbox.enabled=false",
        "trustscf.scf.outbox.initial-backoff=2s",
        "trustscf.scf.outbox.max-backoff=8s",
        "trustscf.scf.outbox.lease=30s",
        "trustscf.scf.ledger.read-timeout=5s"})
@Import({TestContainersConfig.class, ScfCoreIT.Clocks.class})
class ScfCoreIT {

    @TestConfiguration(proxyBeanMethods = false)
    static class Clocks {
        @Bean
        @Primary
        MutableClock mutableClock() {
            return new MutableClock();
        }
    }

    private static final FakeLedger LEDGER = new FakeLedger();
    private static final Pattern STRING_FIELD = Pattern.compile("\"(%s)\"\\s*:\\s*\"([^\"]*)\"");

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
    OutboxDispatcher dispatcher;

    @Autowired
    LedgerOutboxRepository outbox;

    @Autowired
    LedgerClient ledgerClient;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    MySQLContainer mysql;

    private final HttpClient http = HttpClient.newHttpClient();

    @BeforeEach
    void cleanOutbox() {
        // Rows left PENDING by another test must not be dispatched in this one.
        jdbc.sql("DELETE FROM ledger_outbox").update();
        LEDGER.reset();
    }

    // ---------------------------------------------------------------- happy path

    @Test
    void orderToConfirmedReceivableReachesTheLedgerInOrder() throws Exception {
        String rcv = receivedReceivable(80);
        var get = send("GET", "/api/scf/receivables/" + rcv, null, null);
        assertThat(get.statusCode()).isEqualTo(200);
        assertThat(get.body()).contains("\"status\":\"CREATED\"", "\"amount\":1000.00", "\"version\":0");
        String receivableNo = field(get.body(), "receivableNo");

        var confirmed = send("POST", "/api/scf/receivables/" + rcv + "/confirmation", newId(), null);
        assertThat(confirmed.statusCode()).isEqualTo(200);
        assertThat(confirmed.body()).contains("\"status\":\"CONFIRMED\"", "\"version\":1");
        assertThat(confirmed.headers().firstValue("Idempotent-Replayed")).isEmpty();

        // Nothing reached the ledger yet: the business transaction only wrote the outbox.
        assertThat(LEDGER.calls()).isZero();
        List<OutboxMessage> rows = outbox.findByBusinessKey(receivableNo);
        assertThat(rows).extracting(OutboxMessage::status).containsExactly(Status.PENDING, Status.PENDING);

        drain();

        assertThat(LEDGER.accepted()).containsExactly(
                new FakeLedger.Received(receivableNo, "scf-core-outbox-" + rows.get(0).id(), "NONE", "CREATED"),
                new FakeLedger.Received(receivableNo, "scf-core-outbox-" + rows.get(1).id(), "CREATED", "CONFIRMED"));
        assertThat(outbox.findByBusinessKey(receivableNo)).allSatisfy(row -> {
            assertThat(row.status()).isEqualTo(Status.DELIVERED);
            assertThat(row.ledgerMessageId()).isNotNull();
        });
    }

    // ---------------------------------------------------------------- request-id idempotency

    @Test
    void sameRequestIdIsAppliedOnceAndAnsweredTheSameWay() throws Exception {
        String rcv = receivedReceivable(10);
        String requestId = newId();

        var first = send("POST", "/api/scf/receivables/" + rcv + "/confirmation", requestId, null);
        var retry = send("POST", "/api/scf/receivables/" + rcv + "/confirmation", requestId, null);

        assertThat(first.statusCode()).isEqualTo(200);
        assertThat(retry.statusCode()).isEqualTo(200);
        assertThat(retry.headers().firstValue("Idempotent-Replayed")).contains("true");
        assertThat(retry.body()).contains("\"status\":\"CONFIRMED\"", "\"version\":1");
        assertThat(outboxRows(rcv)).hasSize(2); // NONE->CREATED, CREATED->CONFIRMED: no second confirmation

        // The same id for another command is refused, and changes nothing.
        var reused = send("POST", "/api/scf/receivables/" + rcv + "/cancellation", requestId, null);
        assertThat(reused.statusCode()).isEqualTo(409);
        assertThat(reused.body()).contains("SCF.REQUEST_ID_CONFLICT");

        // A new request for a transition that is no longer legal is refused by the state machine.
        var again = send("POST", "/api/scf/receivables/" + rcv + "/confirmation", newId(), null);
        assertThat(again.statusCode()).isEqualTo(409);
        assertThat(again.body()).contains("SCF.ILLEGAL_TRANSITION");
        assertThat(outboxRows(rcv)).hasSize(2);
    }

    @Test
    void createOrderIsIdempotentAndChecksThePayload() throws Exception {
        String requestId = newId();
        String body = orderBody("SKU-IDEMP", 5);
        var first = send("POST", "/api/scf/orders", requestId, body);
        var retry = send("POST", "/api/scf/orders", requestId, body);
        var otherPayload = send("POST", "/api/scf/orders", requestId, orderBody("SKU-IDEMP", 6));

        assertThat(first.statusCode()).isEqualTo(201);
        assertThat(retry.statusCode()).isEqualTo(200);
        assertThat(field(retry.body(), "id")).isEqualTo(field(first.body(), "id"));
        assertThat(otherPayload.statusCode()).isEqualTo(409);
        assertThat(jdbc.sql("SELECT COUNT(*) FROM purchase_order WHERE sku = 'SKU-IDEMP'").query(Long.class).single())
                .isEqualTo(1);
    }

    @Test
    void commandsNeedARequestId() throws Exception {
        var response = send("POST", "/api/scf/orders", null, orderBody("SKU-1", 1));
        assertThat(response.statusCode()).isEqualTo(400);
    }

    // ---------------------------------------------------------------- concurrency

    @Test
    void concurrentConfirmationsSucceedExactlyOnce() throws Exception {
        String rcv = receivedReceivable(10);
        int threads = 16;

        List<HttpResponse<String>> responses = race(threads,
                i -> send("POST", "/api/scf/receivables/" + rcv + "/confirmation", newId(), null));

        assertThat(responses).filteredOn(r -> r.statusCode() == 200).hasSize(1);
        assertThat(responses).filteredOn(r -> r.statusCode() == 409).hasSize(threads - 1)
                .allSatisfy(r -> assertThat(r.body()).containsAnyOf("SCF.CONCURRENT_UPDATE", "SCF.ILLEGAL_TRANSITION"));
        assertThat(jdbc.sql("SELECT version FROM receivable WHERE id = :id").param("id", Long.parseLong(rcv))
                .query(Integer.class).single()).isEqualTo(1);
        assertThat(outboxRows(rcv)).extracting(OutboxMessage::toState).extracting(Enum::name)
                .containsExactly("CREATED", "CONFIRMED");
    }

    @Test
    void concurrentConfirmAndCancelOnlyOneWins() throws Exception {
        String rcv = receivedReceivable(10);

        List<HttpResponse<String>> responses = race(10, i -> send("POST",
                "/api/scf/receivables/" + rcv + (i % 2 == 0 ? "/confirmation" : "/cancellation"), newId(), null));

        // Either confirm then cancel (both legal one after the other) or cancel first and every confirm fails;
        // never two confirmations or two cancellations.
        var transitions = outboxRows(rcv).stream().map(r -> r.toState().name()).toList();
        assertThat(transitions).first().isEqualTo("CREATED");
        assertThat(transitions).isIn(List.of("CREATED", "CONFIRMED"), List.of("CREATED", "CANCELLED"),
                List.of("CREATED", "CONFIRMED", "CANCELLED"));
        assertThat(responses).filteredOn(r -> r.statusCode() == 200).hasSize(transitions.size() - 1);
    }

    @Test
    void concurrentRetriesOfOneRequestApplyItOnce() throws Exception {
        String rcv = receivedReceivable(10);
        String requestId = newId();

        List<HttpResponse<String>> responses = race(8,
                i -> send("POST", "/api/scf/receivables/" + rcv + "/confirmation", requestId, null));

        assertThat(responses).allSatisfy(r -> assertThat(r.statusCode()).isEqualTo(200));
        assertThat(responses).filteredOn(r -> r.headers().firstValue("Idempotent-Replayed").isEmpty()).hasSize(1);
        assertThat(outboxRows(rcv)).hasSize(2);
    }

    // ---------------------------------------------------------------- ledger outage and crashes

    @Test
    void ledgerOutageDoesNotBlockBusinessAndIsCaughtUpLater() throws Exception {
        LEDGER.setDown(true);
        String rcv = receivedReceivable(10);
        var confirmed = send("POST", "/api/scf/receivables/" + rcv + "/confirmation", newId(), null);
        assertThat(confirmed.statusCode()).isEqualTo(200);

        drain();

        // Only the first change was tried: CONFIRMED waits behind CREATED so the ledger sees them in order.
        assertThat(LEDGER.calls()).isEqualTo(1);
        List<OutboxMessage> rows = outboxRows(rcv);
        assertThat(rows.get(0).status()).isEqualTo(Status.PENDING);
        assertThat(rows.get(0).attempts()).isEqualTo(1);
        assertThat(rows.get(0).lastErrorCode()).isEqualTo("LEDGER_UNAVAILABLE");
        assertThat(rows.get(0).nextAttemptAt()).isEqualTo(clock.instant().plusSeconds(2));
        assertThat(rows.get(1).attempts()).isZero();

        // Still down after the backoff: the delay doubles.
        clock.advance(Duration.ofSeconds(2));
        drain();
        assertThat(outboxRows(rcv).get(0).nextAttemptAt()).isEqualTo(clock.instant().plusSeconds(4));

        // Back up: not before the backoff has passed, then everything is caught up, in order.
        LEDGER.setDown(false);
        drain();
        assertThat(LEDGER.accepted()).isEmpty();
        clock.advance(Duration.ofSeconds(4));
        drain();
        assertThat(LEDGER.accepted()).extracting(FakeLedger.Received::to).containsExactly("CREATED", "CONFIRMED");
        assertThat(outboxRows(rcv)).extracting(OutboxMessage::status).containsOnly(Status.DELIVERED);
    }

    @Test
    void processThatDiesAfterCommitBeforeDeliveryIsCaughtUpByTheNextProcess() throws Exception {
        // This context's dispatcher never runs on its own: committed but undelivered, as a crash would leave it.
        String rcv = receivedReceivable(10);
        send("POST", "/api/scf/receivables/" + rcv + "/confirmation", newId(), null);
        assertThat(LEDGER.calls()).isZero();

        // "Restart": a fresh scf-core process on the same database, with its background dispatcher on.
        // Command-line arguments, so they win over application.yml like real environment settings would.
        try (var restarted = new SpringApplicationBuilder(ScfCoreApplication.class).run(
                "--server.port=0",
                "--spring.datasource.url=" + mysql.getJdbcUrl(),
                "--spring.datasource.username=" + mysql.getUsername(),
                "--spring.datasource.password=" + mysql.getPassword(),
                "--trustscf.scf.ledger.base-url=" + LEDGER.baseUrl(),
                "--trustscf.scf.outbox.poll-interval=100ms")) {
            long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
            assertThat(restarted.isRunning()).isTrue();
            while (LEDGER.accepted().size() < 2 && System.nanoTime() < deadline) {
                Thread.sleep(100);
            }
        }

        assertThat(LEDGER.accepted()).extracting(FakeLedger.Received::to).containsExactly("CREATED", "CONFIRMED");
        assertThat(outboxRows(rcv)).extracting(OutboxMessage::status).containsOnly(Status.DELIVERED);
    }

    @Test
    void processThatDiesDuringDeliveryIsRetriedAfterTheLeaseAndDeduplicated() throws Exception {
        String rcv = receivedReceivable(10);
        OutboxMessage row = outboxRows(rcv).getFirst();

        // A worker claims the row and the ledger takes the request, then the process dies before recording it.
        assertThat(outbox.claim(row.id(), row.leaseGeneration(), clock.instant(), clock.instant().plusSeconds(30)))
                .isTrue();
        long firstMessageId = ledgerClient.submitStateChange(row.toRequest());

        // While the lease runs nobody touches it; afterwards it is sent again with the same request id.
        drain();
        assertThat(LEDGER.calls()).isEqualTo(1);
        clock.advance(Duration.ofSeconds(31));
        drain();

        assertThat(LEDGER.calls()).isEqualTo(2);
        assertThat(LEDGER.accepted()).hasSize(1); // the ledger deduplicated the resend
        OutboxMessage delivered = outbox.findById(row.id()).orElseThrow();
        assertThat(delivered.status()).isEqualTo(Status.DELIVERED);
        assertThat(delivered.ledgerMessageId()).isEqualTo(firstMessageId);
        assertThat(delivered.attempts()).isEqualTo(2);
    }

    // ---------------------------------------------------------------- helpers

    /** Place, ship and receive an order of 100 x 12.50; returns the new receivable's id. */
    private String receivedReceivable(int receivedQuantity) throws Exception {
        var placed = send("POST", "/api/scf/orders", newId(), orderBody("SKU-FRUIT", 100));
        assertThat(placed.statusCode()).as(placed.body()).isEqualTo(201);
        String order = field(placed.body(), "id");
        assertThat(send("POST", "/api/scf/orders/" + order + "/shipment", newId(), null).statusCode()).isEqualTo(200);
        var received = send("POST", "/api/scf/orders/" + order + "/receipt", newId(),
                "{\"receivedQuantity\":" + receivedQuantity + "}");
        assertThat(received.statusCode()).as(received.body()).isEqualTo(200);
        Matcher m = Pattern.compile("\"receivable\":\\{\"id\":\"(\\d+)\"").matcher(received.body());
        assertThat(m.find()).as(received.body()).isTrue();
        return m.group(1);
    }

    private static String orderBody(String sku, int quantity) {
        return """
                {"buyerId":"BUYER-001","supplierId":"SUPPLIER-001","sku":"%s","quantity":%d,"unitPrice":12.50,
                 "paymentTermDays":30}""".formatted(sku, quantity);
    }

    private List<OutboxMessage> outboxRows(String receivableId) {
        String no = jdbc.sql("SELECT receivable_no FROM receivable WHERE id = :id")
                .param("id", Long.parseLong(receivableId)).query(String.class).single();
        return outbox.findByBusinessKey(no);
    }

    /** Runs the dispatcher until nothing more is due now (blocked successors become due as predecessors land). */
    private void drain() {
        for (int i = 0; i < 10 && dispatcher.dispatchDue(50) > 0; i++) {
            // keep going
        }
    }

    private interface Call {
        HttpResponse<String> run(int index) throws Exception;
    }

    private static List<HttpResponse<String>> race(int threads, Call call) throws Exception {
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(threads)) {
            List<Future<HttpResponse<String>>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                int index = i;
                Callable<HttpResponse<String>> task = () -> {
                    start.await();
                    return call.run(index);
                };
                futures.add(pool.submit(task));
            }
            start.countDown();
            List<HttpResponse<String>> responses = new ArrayList<>();
            for (var f : futures) {
                responses.add(f.get());
            }
            return responses;
        }
    }

    private HttpResponse<String> send(String method, String path, String requestId, String json)
            throws IOException, InterruptedException {
        var builder = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .method(method, json == null ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(json))
                .header("Content-Type", "application/json");
        if (requestId != null) {
            builder.header("Idempotency-Key", requestId);
        }
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static String newId() {
        return UUID.randomUUID().toString();
    }

    private static String field(String json, String name) {
        Matcher m = Pattern.compile(STRING_FIELD.pattern().formatted(Pattern.quote(name))).matcher(json);
        assertThat(m.find()).as("field %s in %s", name, json).isTrue();
        return m.group(2);
    }
}
