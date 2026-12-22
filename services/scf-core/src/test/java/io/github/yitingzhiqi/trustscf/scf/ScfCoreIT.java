package io.github.yitingzhiqi.trustscf.scf;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.yitingzhiqi.trustscf.scf.outbox.LedgerClient;
import io.github.yitingzhiqi.trustscf.scf.outbox.LedgerOutboxRepository;
import io.github.yitingzhiqi.trustscf.scf.outbox.OutboxDispatcher;
import io.github.yitingzhiqi.trustscf.scf.outbox.OutboxMessage;
import io.github.yitingzhiqi.trustscf.scf.outbox.OutboxMessage.DeliveryType;
import io.github.yitingzhiqi.trustscf.scf.outbox.OutboxMessage.Status;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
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
 * commit but before (or during) delivery. T106 adds concurrent financing, human confirmation
 * and financing event anchors.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "trustscf.scf.outbox.enabled=false",
        // Business events wait in event_outbox; ScfEventsIT publishes them to a real Kafka (T111).
        "trustscf.scf.events.enabled=false",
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
    private static final String OPERATOR_TOKEN = newId();
    private static final Pattern STRING_FIELD = Pattern.compile("\"(%s)\"\\s*:\\s*\"([^\"]*)\"");

    @DynamicPropertySource
    static void ledger(DynamicPropertyRegistry registry) {
        registry.add("trustscf.scf.ledger.base-url", LEDGER::baseUrl);
        registry.add("trustscf.scf.financing.operator-token", () -> OPERATOR_TOKEN);
    }

    @AfterAll
    static void stopLedger() {
        LEDGER.close();
    }

    @LocalServerPort
    int port;

    // Callers as gateway-edge forwards them: {X-Caller-Id, X-Caller-Roles}.
    private static final String[] BUYER = {"BUYER-001", "BUYER"};
    private static final String[] SUPPLIER = {"SUPPLIER-001", "SUPPLIER"};
    private static final String[] FUNDER = {"FUNDER-001", "FUNDER"};
    private static final String[] AGENT = {"risk-agent", "RISK_AGENT"};
    private static final String[] OPERATOR = {"ops-1", "OPERATOR"};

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

    // ---------------------------------------------------------------- caller authorization (T112)

    @Test
    void onlyTheDebtorConfirmsAndRefusalsChangeNothing() throws Exception {
        String rcv = receivedReceivable(10);
        String path = "/api/scf/receivables/" + rcv + "/confirmation";
        String[][] refused = {SUPPLIER, FUNDER, AGENT, {"BUYER-002", "BUYER"}, {"SUPPLIER-001", "BUYER"},
            {"BUYER-001", ""}};
        for (String[] caller : refused) {
            assertProblem(sendAs(caller, "POST", path, newId(), null, null), 403, "COMMON.FORBIDDEN");
        }
        assertProblem(sendAs(null, "POST", path, newId(), null, null), 401, "COMMON.UNAUTHORIZED");
        assertThat(outboxRows(rcv)).hasSize(1); // only NONE->CREATED

        assertThat(sendAs(BUYER, "POST", path, newId(), null, null).statusCode()).isEqualTo(200);
        assertThat(outboxRows(rcv)).hasSize(2);
    }

    @Test
    void anotherCallerCannotReplaySomeoneElsesRequestId() throws Exception {
        String rcv = receivedReceivable(10);
        String path = "/api/scf/receivables/" + rcv + "/confirmation";
        String requestId = newId();
        assertThat(sendAs(BUYER, "POST", path, requestId, null, null).statusCode()).isEqualTo(200);

        var stolen = sendAs(SUPPLIER, "POST", path, requestId, null, null);
        assertProblem(stolen, 403, "COMMON.FORBIDDEN");
        assertThat(stolen.headers().firstValue("Idempotent-Replayed")).isEmpty();
        assertThat(stolen.body()).doesNotContain("CONFIRMED");
    }

    @Test
    void theRiskAgentReadsButCannotDecide() throws Exception {
        String rcv = receivedReceivable(10);
        assertThat(sendAs(AGENT, "GET", "/api/scf/receivables/" + rcv, null, null, null).statusCode())
                .isEqualTo(200);
        assertThat(sendAs(BUYER, "POST", "/api/scf/receivables/" + rcv + "/confirmation", newId(), null, null)
                .statusCode()).isEqualTo(200);
        var applied = sendAs(SUPPLIER, "POST", "/api/scf/receivables/" + rcv + "/financings", newId(),
                "{\"applicationRef\":\"APP-AGENT\",\"amount\":100.00}", null);
        assertThat(applied.statusCode()).as(applied.body()).isEqualTo(201);
        String fin = "/api/scf/receivables/" + rcv + "/financings/" + field(applied.body(), "id");

        assertThat(sendAs(AGENT, "GET", fin, null, null, null).statusCode()).isEqualTo(200);
        assertProblem(sendAs(AGENT, "POST", fin + "/approval", newId(), null, null), 403, "COMMON.FORBIDDEN");
        assertProblem(sendAs(SUPPLIER, "POST", fin + "/approval", newId(), null, null), 403, "COMMON.FORBIDDEN");
        assertThat(sendAs(FUNDER, "GET", fin, null, null, null).body()).contains("\"status\":\"REQUESTED\"");
        // A party of another deal sees nothing of this one.
        assertProblem(sendAs(new String[] {"BUYER-002", "BUYER"}, "GET", fin, null, null, null), 403,
                "COMMON.FORBIDDEN");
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

    @Test
    void concurrentFinancingsShareCreditAndCanUseTheExactRemainingAmount() throws Exception {
        String rcv = confirmedReceivable();
        String collection = financingCollection(rcv);

        var responses = race(12, i -> apply(collection, newId(), "APP-" + i, "30.00"));

        assertThat(responses).filteredOn(r -> r.statusCode() == 201).hasSize(3);
        assertThat(responses).filteredOn(r -> r.statusCode() == 409).hasSize(9)
                .allSatisfy(r -> assertThat(r.body()).contains("SCF.INSUFFICIENT_FINANCING_CREDIT"));
        assertThat(remaining(rcv)).isEqualByComparingTo("10.00");
        assertThat(apply(collection, newId(), "LAST", "10.00").statusCode()).isEqualTo(201);
        assertProblem(apply(collection, newId(), "OVER", "0.01"), 409, "SCF.INSUFFICIENT_FINANCING_CREDIT");
        assertThat(remaining(rcv)).isEqualByComparingTo("0.00");
        assertThat(jdbc.sql("SELECT SUM(amount) FROM financing WHERE receivable_id = :id")
                .param("id", Long.parseLong(rcv)).query(BigDecimal.class).single()).isEqualByComparingTo("100.00");
        assertThat(outboxRows(rcv)).extracting(OutboxMessage::toState).extracting(Enum::name)
                .containsExactly("CREATED", "CONFIRMED", "FINANCING_REQUESTED");
    }

    @Test
    void duplicateApplicationRollsBackCreditEvenWithDifferentRequestKeys() throws Exception {
        String rcv = confirmedReceivable();
        String collection = financingCollection(rcv);

        var responses = race(8, i -> apply(collection, newId(), "ONE-APPLICATION", "25.00"));

        assertThat(responses).filteredOn(r -> r.statusCode() == 201).singleElement().satisfies(created ->
                assertNoFinancingEvents(field(created.body(), "financingNo")));
        assertThat(responses).filteredOn(r -> r.statusCode() == 409).hasSize(7)
                .allSatisfy(r -> assertThat(r.body()).contains("SCF.DUPLICATE_FINANCING_APPLICATION"));
        assertThat(remaining(rcv)).isEqualByComparingTo("75.00");
        assertThat(apply(collection, newId(), "REST", "75.00").statusCode()).isEqualTo(201);
        assertProblem(apply(collection, newId(), "ONE-APPLICATION", "25.00"), 409,
                "SCF.DUPLICATE_FINANCING_APPLICATION");
    }

    @Test
    void financingRequiresAConfirmedReceivableAndValidPrincipal() throws Exception {
        String rcv = receivedReceivable(8);
        String collection = financingCollection(rcv);
        assertProblem(apply(collection, newId(), "TOO-EARLY", "50.00"), 409, "SCF.ILLEGAL_TRANSITION");
        assertThat(post("/api/scf/receivables/" + rcv + "/confirmation", newId()).statusCode()).isEqualTo(200);
        for (String invalid : List.of("-1.00", "0.00", "1.001", "10000000000000000", "null")) {
            assertProblem(apply(collection, newId(), "INVALID", invalid), 400, "SCF.INVALID_FINANCING_AMOUNT");
        }
        assertThat(remaining(rcv)).isEqualByComparingTo("100.00");
        assertThat(receivableStatus(rcv)).isEqualTo("CONFIRMED");
        assertThat(outboxRows(rcv)).hasSize(2);
    }

    @Test
    void disbursementRequiresAnOperatorAndAnUnexpiredMatchingConfirmation() throws Exception {
        String rcv = confirmedReceivable();
        String loan = createFinancing(rcv, "MANUAL", "60.00");
        String path = financingCollection(rcv) + "/" + loan;
        String confirmPath = "/api/scf/internal" + path.substring("/api/scf".length()) + "/disbursement-confirmation";
        String operator = "Bearer " + OPERATOR_TOKEN;

        assertProblem(post(path + "/disbursement-preparation", newId()), 409, "SCF.ILLEGAL_TRANSITION");
        assertThat(post(path + "/approval", newId()).statusCode()).isEqualTo(200);
        assertThat(post(path + "/disbursement", newId()).statusCode()).isEqualTo(404);
        assertProblem(send("POST", confirmPath, newId(), confirmationBody("1"), operator), 409,
                "SCF.DISBURSEMENT_CONFIRMATION_REQUIRED");
        assertProblem(post(path + "/settlement", newId()), 409, "SCF.ILLEGAL_TRANSITION");

        String prepareKey = newId();
        var prepared = post(path + "/disbursement-preparation", prepareKey);
        assertThat(prepared.statusCode()).isEqualTo(201);
        String oldId = field(prepared.body(), "id");
        String oldConfirmation = confirmationBody(oldId);
        assertProblem(post(path + "/disbursement-preparation", newId()), 409,
                "SCF.DISBURSEMENT_CONFIRMATION_PENDING");
        assertProblem(send("POST", confirmPath, newId(), oldConfirmation), 403, "COMMON.FORBIDDEN");
        assertProblem(send("POST", confirmPath, newId(), oldConfirmation, "Bearer " + newId()), 403, "COMMON.FORBIDDEN");

        clock.advance(Duration.ofMinutes(5));
        assertProblem(send("POST", confirmPath, newId(), oldConfirmation, operator), 409,
                "SCF.DISBURSEMENT_CONFIRMATION_EXPIRED");
        assertThat(send("GET", path, null, null).body()).contains("\"status\":\"PENDING_CONFIRMATION\"");
        assertNoFinancingEvents("FIN-" + loan);

        var replacement = post(path + "/disbursement-preparation", newId());
        assertThat(replacement.statusCode()).isEqualTo(201);
        String newConfirmation = confirmationBody(field(replacement.body(), "id"));
        assertThat(replacement.body()).doesNotContain("\"id\":\"" + oldId + "\"");
        var preparedReplay = post(path + "/disbursement-preparation", prepareKey);
        assertReplayed(preparedReplay);
        assertThat(preparedReplay.body()).isEqualTo(prepared.body());
        assertProblem(send("POST", confirmPath, newId(), oldConfirmation, operator), 409,
                "SCF.DISBURSEMENT_CONFIRMATION_REQUIRED");

        var confirms = race(8, i -> send("POST", confirmPath, newId(), newConfirmation, operator));
        assertThat(confirms).filteredOn(r -> r.statusCode() == 200).singleElement()
                .satisfies(r -> assertThat(r.body()).contains("\"status\":\"DISBURSED\""));
        assertThat(confirms).filteredOn(r -> r.statusCode() == 409).hasSize(7)
                .allSatisfy(r -> assertThat(r.body()).contains("SCF.DISBURSEMENT_CONFIRMATION_REQUIRED"));
        assertThat(outbox.findByBusinessKey("FIN-" + loan + ":DISBURSED")).singleElement()
                .satisfies(row -> assertThat(row.deliveryType()).isEqualTo(DeliveryType.ANCHOR));
    }

    @Test
    void writesReplayAndFinancingEventsAreAnchoredWithCanonicalHashes() throws Exception {
        String rcv = confirmedReceivable();
        String collection = financingCollection(rcv);
        String applyKey = newId();
        var applied = apply(collection, applyKey, "FIRST", "60");
        assertThat(applied.statusCode()).isEqualTo(201);
        var applyReplay = apply(collection, applyKey, "FIRST", "60.00");
        assertReplayed(applyReplay);
        assertThat(applyReplay.body()).isEqualTo(applied.body());
        assertProblem(apply(collection, applyKey, "FIRST", "65"), 409, "SCF.REQUEST_ID_CONFLICT");

        String first = field(applied.body(), "id");
        Instant firstDisbursedAt = clock.instant();
        String firstConfirmation = disburseWithReplays(rcv, first);
        // New financing is allowed after the parent has already reached FINANCED.
        String second = createFinancing(rcv, "SECOND", "25");
        clock.advance(Duration.ofMillis(1));
        Instant secondDisbursedAt = clock.instant();
        String secondConfirmation = disburseWithReplays(rcv, second);
        clock.advance(Duration.ofMillis(1));
        Instant firstSettledAt = clock.instant();
        settleWithReplay(rcv, first);
        assertThat(receivableStatus(rcv)).isEqualTo("FINANCED");
        assertThat(remaining(rcv)).isEqualByComparingTo("15.00");
        assertProblem(apply(collection, newId(), "OVER-LIFETIME", "15.01"), 409, "SCF.INSUFFICIENT_FINANCING_CREDIT");
        clock.advance(Duration.ofMillis(1));
        Instant secondSettledAt = clock.instant();
        settleWithReplay(rcv, second);
        assertThat(receivableStatus(rcv)).isEqualTo("SETTLED");
        assertProblem(apply(collection, newId(), "AFTER-CLOSE", "1"), 409, "SCF.ILLEGAL_TRANSITION");

        assertThat(LEDGER.calls()).isZero();
        assertThat(outbox.countByStatus(Status.PENDING)).isEqualTo(9);
        drain();
        assertThat(LEDGER.accepted()).allSatisfy(row -> assertThat(row.businessKey()).isEqualTo("RCV-" + rcv))
                .extracting(r -> r.from() + "->" + r.to())
                .containsExactly("NONE->CREATED", "CREATED->CONFIRMED", "CONFIRMED->FINANCING_REQUESTED",
                        "FINANCING_REQUESTED->FINANCED", "FINANCED->SETTLED");
        assertThat(outboxRows(rcv)).allSatisfy(row -> assertThat(row.deliveryType()).isEqualTo(DeliveryType.STATE_CHANGE))
                .extracting(OutboxMessage::status).containsOnly(Status.DELIVERED);
        assertThat(LEDGER.anchors()).hasSize(4);
        assertAnchor(first, rcv, "DISBURSED", "60.00", firstConfirmation, firstDisbursedAt);
        assertAnchor(second, rcv, "DISBURSED", "25.00", secondConfirmation, secondDisbursedAt);
        assertAnchor(first, rcv, "SETTLED", "60.00", firstConfirmation, firstSettledAt);
        assertAnchor(second, rcv, "SETTLED", "25.00", secondConfirmation, secondSettledAt);
    }

    @Test
    void rejectionReleasesReservationOnceAndReopensAnUnfinancedReceivable() throws Exception {
        String rcv = confirmedReceivable();
        String first = createFinancing(rcv, "REJECT", "100.00");
        String path = financingCollection(rcv) + "/" + first;
        assertThat(post(path + "/approval", newId()).statusCode()).isEqualTo(200);
        assertThat(post(path + "/disbursement-preparation", newId()).statusCode()).isEqualTo(201);

        String rejectKey = newId();
        var rejected = post(path + "/rejection", rejectKey);
        assertThat(rejected.statusCode()).isEqualTo(200);
        assertThat(rejected.body()).contains("\"status\":\"REJECTED\"");
        assertReplayed(post(path + "/rejection", rejectKey));
        assertProblem(post(path + "/rejection", newId()), 409, "SCF.ILLEGAL_TRANSITION");
        assertNoFinancingEvents("FIN-" + first);
        assertThat(outboxRows(rcv)).extracting(OutboxMessage::toState).extracting(Enum::name)
                .containsExactly("CREATED", "CONFIRMED", "FINANCING_REQUESTED", "CONFIRMED");
        assertThat(remaining(rcv)).isEqualByComparingTo("100.00");
        assertThat(receivableStatus(rcv)).isEqualTo("CONFIRMED");
        assertThat(apply(financingCollection(rcv), newId(), "REPLACEMENT", "100.00").statusCode()).isEqualTo(201);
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
                "--trustscf.scf.outbox.poll-interval=100ms",
                "--trustscf.scf.events.enabled=false")) {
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

    // ---------------------------------------------------------------- failed messages (T615)

    @Test
    void anOperatorReplaysARefusedChangeAfterTheCauseIsFixed() throws Exception {
        String rcv = receivedReceivable(10);
        LEDGER.setRejection("LEDGER.STATE_MISMATCH");
        drain();
        OutboxMessage row = outboxRows(rcv).getFirst();
        assertThat(row.status()).isEqualTo(Status.FAILED);

        String path = "/api/scf/ops/outbox/" + row.id();
        assertProblem(sendAs(FUNDER, "POST", path + "/replay", null, null, null), 403, "COMMON.FORBIDDEN");
        assertThat(sendAs(OPERATOR, "GET", "/api/scf/ops/outbox", null, null, null).body())
                .contains("\"id\":\"" + row.id() + "\"", "\"lastErrorCode\":\"LEDGER.STATE_MISMATCH\"");

        // Cause not fixed yet: the same rejection comes back.
        assertThat(sendAs(OPERATOR, "POST", path + "/replay", null, null, null).body())
                .contains("\"status\":\"PENDING\"");
        drain();
        assertThat(outboxRows(rcv).getFirst().status()).isEqualTo(Status.FAILED);

        LEDGER.setRejection(null);
        var replays = race(6, i -> sendAs(OPERATOR, "POST", path + "/replay", null, null, null));
        assertThat(replays).allSatisfy(r -> assertThat(r.statusCode()).as(r.body()).isEqualTo(200));
        drain();

        assertThat(LEDGER.accepted()).singleElement().extracting(FakeLedger.Received::requestId)
                .as("the original request id").isEqualTo("scf-core-outbox-" + row.id());
        var after = sendAs(OPERATOR, "GET", path, null, null, null);
        assertThat(after.body()).contains("\"status\":\"DELIVERED\"", "\"operatorId\":\"ops-1\"");
        assertThat(jdbc.sql("SELECT COUNT(*) FROM ledger_outbox_operation WHERE message_id = :id")
                .param("id", row.id()).query(Long.class).single()).as("six concurrent replays, one action").isEqualTo(2);
        assertProblem(sendAs(OPERATOR, "POST", path + "/replay", null, null, null), 409,
                "SCF.OUTBOX_MESSAGE_NOT_REPLAYABLE");
    }

    @Test
    void anOvertakenChangeCanOnlyBeDiscarded() throws Exception {
        String rcv = receivedReceivable(10);
        LEDGER.setRejection("LEDGER.STATE_MISMATCH");
        drain();
        LEDGER.setRejection(null);
        assertThat(send("POST", "/api/scf/receivables/" + rcv + "/confirmation", newId(), null).statusCode())
                .isEqualTo(200);
        long id = outboxRows(rcv).getFirst().id();
        String path = "/api/scf/ops/outbox/" + id;

        assertProblem(sendAs(OPERATOR, "POST", path + "/replay", null, null, null), 409,
                "SCF.OUTBOX_MESSAGE_NOT_REPLAYABLE");
        assertThat(sendAs(OPERATOR, "POST", path + "/discard", null, null, null).statusCode()).isEqualTo(400);
        for (int i = 0; i < 2; i++) {
            var discarded = sendAs(OPERATOR, "POST", path + "/discard", null, "{\"reason\":\"fixed by hand\"}", null);
            assertThat(discarded.statusCode()).as(discarded.body()).isEqualTo(200);
            assertThat(discarded.body()).contains("\"status\":\"DISCARDED\"", "\"reason\":\"fixed by hand\"");
        }
        assertThat(jdbc.sql("SELECT COUNT(*) FROM ledger_outbox_operation WHERE message_id = :id")
                .param("id", id).query(Long.class).single()).isEqualTo(1);
        drain();
        assertThat(LEDGER.accepted()).extracting(FakeLedger.Received::to).containsExactly("CONFIRMED");
        assertThat(outbox.countByStatus(Status.FAILED)).isZero();
    }

    // ---------------------------------------------------------------- helpers

    private String confirmedReceivable() throws Exception {
        String rcv = receivedReceivable(8); // 8 x 12.50 = 100.00
        assertThat(post("/api/scf/receivables/" + rcv + "/confirmation", newId()).statusCode()).isEqualTo(200);
        return rcv;
    }

    private String receivableStatus(String receivableId) throws Exception {
        return field(send("GET", "/api/scf/receivables/" + receivableId, null, null).body(), "status");
    }

    private static String financingCollection(String receivableId) {
        return "/api/scf/receivables/" + receivableId + "/financings";
    }

    private HttpResponse<String> apply(String path, String key, String applicationRef, String amount) throws Exception {
        return send("POST", path, key, """
                {"applicationRef":"%s","amount":%s}
                """.formatted(applicationRef, amount));
    }

    private String createFinancing(String receivableId, String applicationRef, String amount) throws Exception {
        var applied = apply(financingCollection(receivableId), newId(), applicationRef, amount);
        assertThat(applied.statusCode()).as(applied.body()).isEqualTo(201);
        assertThat(applied.body()).contains("\"status\":\"REQUESTED\"");
        return field(applied.body(), "id");
    }

    private BigDecimal remaining(String receivableId) {
        return jdbc.sql("SELECT financing_remaining FROM receivable WHERE id = :id")
                .param("id", Long.parseLong(receivableId)).query(BigDecimal.class).single();
    }

    private static String confirmationBody(String id) {
        return "{\"confirmationId\":\"" + id + "\"}";
    }

    private String disburseWithReplays(String receivableId, String id) throws Exception {
        String path = financingCollection(receivableId) + "/" + id;
        String confirmPath = "/api/scf/internal" + path.substring("/api/scf".length()) + "/disbursement-confirmation";
        String approveKey = newId();
        String prepareKey = newId();
        String confirmKey = newId();
        var approved = post(path + "/approval", approveKey);
        assertThat(approved.statusCode()).isEqualTo(200);
        assertThat(approved.body()).contains("\"status\":\"APPROVED\"");
        assertReplayed(post(path + "/approval", approveKey));
        var prepared = post(path + "/disbursement-preparation", prepareKey);
        assertThat(prepared.statusCode()).isEqualTo(201);
        var prepareReplay = post(path + "/disbursement-preparation", prepareKey);
        assertReplayed(prepareReplay);
        assertThat(prepareReplay.body()).isEqualTo(prepared.body());
        assertThat(send("GET", path, null, null).body()).contains("\"status\":\"PENDING_CONFIRMATION\"");
        String confirmation = field(prepared.body(), "id");
        String body = confirmationBody(confirmation);
        String operator = "Bearer " + OPERATOR_TOKEN;
        var confirmed = send("POST", confirmPath, confirmKey, body, operator);
        assertThat(confirmed.statusCode()).as(confirmed.body()).isEqualTo(200);
        assertThat(confirmed.body()).contains("\"status\":\"DISBURSED\"");
        assertReplayed(send("POST", confirmPath, confirmKey, body, operator));
        assertProblem(send("POST", confirmPath, confirmKey, body), 403, "COMMON.FORBIDDEN");
        assertProblem(send("POST", confirmPath, confirmKey, confirmationBody("1"), operator), 409,
                "SCF.REQUEST_ID_CONFLICT");
        return confirmation;
    }

    private void settleWithReplay(String receivableId, String id) throws Exception {
        String path = financingCollection(receivableId) + "/" + id + "/settlement";
        String key = newId();
        var settled = post(path, key);
        assertThat(settled.statusCode()).isEqualTo(200);
        assertThat(settled.body()).contains("\"status\":\"SETTLED\"");
        assertReplayed(post(path, key));
    }

    private void assertNoFinancingEvents(String financingNo) {
        assertThat(jdbc.sql("SELECT COUNT(*) FROM ledger_outbox WHERE business_key = :key OR business_key LIKE :events")
                .param("key", financingNo).param("events", financingNo + ":%").query(Long.class).single()).isZero();
    }

    private void assertAnchor(String id, String receivableId, String eventType, String amount, String confirmationId,
            Instant eventTime) throws Exception {
        String key = "FIN-" + id + ":" + eventType;
        String payload = jdbc.sql("SELECT anchor_payload FROM ledger_outbox WHERE business_key = :key")
                .param("key", key).query(String.class).single();
        String[] fields = payload.split("\n", -1);
        assertThat(fields).hasSize(8).startsWith("trustscf.financing.v1", eventType, "FIN-" + id, "RCV-" + receivableId,
                amount, "CNY", confirmationId);
        assertThat(fields[7]).matches(".*\\.\\d{3}Z");
        assertThat(Instant.parse(fields[7])).isEqualTo(eventTime);
        String expectedHash = HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(payload.getBytes(StandardCharsets.UTF_8)));
        assertThat(LEDGER.anchors()).contains(new FakeLedger.ReceivedAnchor(key, expectedHash));
        assertThat(outbox.findByBusinessKey(key)).singleElement().satisfies(row -> {
            assertThat(row.status()).isEqualTo(Status.DELIVERED);
            assertThat(row.deliveryType()).isEqualTo(DeliveryType.ANCHOR);
            assertThat(row.anchorHash().toHex()).isEqualTo(expectedHash);
            assertThat(row.fromState()).isNull();
            assertThat(row.toState()).isNull();
        });
    }

    private HttpResponse<String> post(String path, String key) throws IOException, InterruptedException {
        return send("POST", path, key, null);
    }

    private static void assertProblem(HttpResponse<String> response, int status, String code) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        assertThat(response.body()).contains("\"code\":\"" + code + "\"");
    }

    private static void assertReplayed(HttpResponse<String> response) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat(response.headers().firstValue("Idempotent-Replayed")).contains("true");
    }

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
        return send(method, path, requestId, json, null);
    }

    private HttpResponse<String> send(String method, String path, String requestId, String json, String authorization)
            throws IOException, InterruptedException {
        return sendAs(defaultCaller(method, path), method, path, requestId, json, authorization);
    }

    /**
     * The caller the gateway would vouch for in the happy path (T112): the party or role that owns
     * the action. {@code null} for internal endpoints, which the gateway never forwards.
     */
    private static String[] defaultCaller(String method, String path) {
        if (path.contains("/internal/")) {
            return null;
        }
        if (method.equals("GET")) {
            return FUNDER;
        }
        if (path.endsWith("/shipment") || path.endsWith("/financings")
                || path.matches(".*/receivables/\\d+/cancellation")) {
            return SUPPLIER;
        }
        if (path.matches(".*/financings/\\d+/.*")) {
            return FUNDER;
        }
        return BUYER;
    }

    private HttpResponse<String> sendAs(String[] caller, String method, String path, String requestId, String json,
            String authorization) throws IOException, InterruptedException {
        var builder = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .method(method, json == null ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(json))
                .header("Content-Type", "application/json");
        if (caller != null) {
            builder.header("X-Caller-Id", caller[0]);
            if (!caller[1].isEmpty()) {
                builder.header("X-Caller-Roles", caller[1]);
            }
        }
        if (requestId != null) {
            builder.header("Idempotency-Key", requestId);
        }
        if (authorization != null) {
            builder.header("Authorization", authorization);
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
