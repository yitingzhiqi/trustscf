package io.github.yitingzhiqi.trustscf.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.yitingzhiqi.trustscf.ledger.api.Digest;
import io.github.yitingzhiqi.trustscf.ledger.chain.InMemoryLedgerService;
import io.github.yitingzhiqi.trustscf.ledger.outbox.LedgerMessage;
import io.github.yitingzhiqi.trustscf.ledger.outbox.LedgerMessageDispatcher;
import io.github.yitingzhiqi.trustscf.ledger.outbox.LedgerMessageRepository;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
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
import org.junit.jupiter.api.AfterEach;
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

/**
 * The whole service on a real MySQL 8.4, with a chain whose outage the test switches on and off.
 * The background dispatcher is off so that each test decides exactly when retries run; time is a
 * {@link MutableClock}, so backoff is checked without sleeping.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "trustscf.ledger.chain.mode=IN_MEMORY",
        "trustscf.ledger.dispatch.enabled=false",
        "trustscf.ledger.dispatch.max-attempts=3",
        "trustscf.ledger.dispatch.initial-backoff=1s",
        "trustscf.ledger.dispatch.max-backoff=4s"})
@Import({TestContainersConfig.class, LedgerServiceIT.FlakyChain.class})
class LedgerServiceIT {

    @TestConfiguration(proxyBeanMethods = false)
    static class FlakyChain {

        @Bean
        @Primary
        MutableClock mutableClock() {
            return new MutableClock();
        }

        @Bean
        @Primary
        FlakyLedgerService flakyLedger(Clock clock) {
            return new FlakyLedgerService(new InMemoryLedgerService(clock));
        }
    }

    private static final Pattern MESSAGE_ID = Pattern.compile("\"messageId\":(\\d+)");

    @LocalServerPort
    int port;

    @Autowired
    FlakyLedgerService chain;

    @Autowired
    MutableClock clock;

    @Autowired
    LedgerMessageDispatcher dispatcher;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    LedgerMessageRepository repository;

    private final HttpClient http = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).build();
    private String prefix;

    @BeforeEach
    void setUp() {
        chain.setAvailable(true);
        chain.resetWrites();
        prefix = "IT-" + UUID.randomUUID().toString().substring(0, 8) + "-";
    }

    @AfterEach
    void drainLeftovers() {
        // Keep tests independent: nothing a test left PENDING may be picked up by the next one.
        jdbc.sql("UPDATE ledger_message SET status = 'DEAD' WHERE status = 'PENDING'").update();
    }

    // ------------------------------------------------------------------ helpers

    private HttpResponse<String> post(String path, String json) throws IOException, InterruptedException {
        return http.send(HttpRequest.newBuilder(uri(path))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json))
                .build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> get(String path) throws IOException, InterruptedException {
        return http.send(HttpRequest.newBuilder(uri(path)).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private URI uri(String path) {
        return URI.create("http://localhost:" + port + path);
    }

    private String key(String name) {
        return prefix + name;
    }

    private static String sha(String content) {
        return Digest.sha256(content.getBytes(StandardCharsets.UTF_8)).toHex();
    }

    private HttpResponse<String> anchor(String key, String hash) throws IOException, InterruptedException {
        return post("/api/ledger/anchors", "{\"businessKey\":\"" + key + "\",\"hash\":\"" + hash + "\"}");
    }

    private HttpResponse<String> stateChange(String key, String requestId, String from, String to)
            throws IOException, InterruptedException {
        return post("/api/ledger/state-changes", "{\"businessKey\":\"" + key + "\",\"requestId\":\"" + requestId
                + "\",\"from\":\"" + from + "\",\"to\":\"" + to + "\"}");
    }

    private static long messageId(HttpResponse<String> response) {
        Matcher m = MESSAGE_ID.matcher(response.body());
        assertThat(m.find()).as(response.body()).isTrue();
        return Long.parseLong(m.group(1));
    }

    private int rows(String businessKey) {
        return jdbc.sql("SELECT COUNT(*) FROM ledger_message WHERE business_key = :k").param("k", businessKey)
                .query(Integer.class).single();
    }

    // ------------------------------------------------------------------ tests

    @Test
    void anchorIsWrittenAtOnceWhenTheChainIsUp() throws Exception {
        String key = key("doc");
        String hash = sha("bill of lading v1");

        var response = anchor(key, hash);

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).contains("\"status\":\"SUCCEEDED\"", "\"applied\":true", "\"duplicate\":false");
        var verify = get("/api/ledger/anchors/" + key + "/verification?hash=" + hash);
        assertThat(verify.statusCode()).isEqualTo(200);
        assertThat(verify.body()).contains("\"status\":\"MATCH\"");
        assertThat(get("/api/ledger/anchors/" + key + "/verification?hash=" + sha("tampered")).body())
                .contains("\"status\":\"MISMATCH\"");
    }

    @Test
    void sameKeyAndHashTwiceReachesTheChainOnce() throws Exception {
        String key = key("doc");
        String hash = sha("invoice");

        var first = anchor(key, hash);
        var second = anchor(key, "0x" + hash.toUpperCase());

        assertThat(first.statusCode()).isEqualTo(200);
        assertThat(second.statusCode()).isEqualTo(200);
        assertThat(second.body()).contains("\"duplicate\":true");
        assertThat(messageId(second)).isEqualTo(messageId(first));
        assertThat(chain.writes()).isEqualTo(1);
        assertThat(rows(key)).isEqualTo(1);
    }

    @Test
    void concurrentIdenticalRequestsCreateOneMessage() throws Exception {
        String key = key("race");
        String hash = sha("race");
        int threads = 8;
        var start = new CountDownLatch(1);
        List<Future<HttpResponse<String>>> results = new ArrayList<>();
        try (var pool = Executors.newFixedThreadPool(threads)) {
            for (int i = 0; i < threads; i++) {
                results.add(pool.submit((Callable<HttpResponse<String>>) () -> {
                    start.await();
                    return anchor(key, hash);
                }));
            }
            start.countDown();
            for (var f : results) {
                // Either the winner's receipt or a duplicate of it; a loser that saw the row still PENDING gets 202.
                assertThat(f.get().statusCode()).isIn(200, 202);
            }
        }
        assertThat(rows(key)).isEqualTo(1);
        assertThat(chain.writes()).isEqualTo(1);
    }

    @Test
    void stateChangeIsIdempotentByRequestId() throws Exception {
        String key = key("rcv");

        var first = stateChange(key, "req-1", "NONE", "CREATED");
        var again = stateChange(key, "req-1", "NONE", "CREATED");
        var reused = stateChange(key, "req-1", "CREATED", "CONFIRMED");

        assertThat(first.statusCode()).isEqualTo(200);
        assertThat(again.statusCode()).isEqualTo(200);
        assertThat(again.body()).contains("\"duplicate\":true");
        assertThat(chain.writes()).isEqualTo(1);
        assertThat(reused.statusCode()).isEqualTo(409);
        assertThat(reused.body()).contains("\"code\":\"LEDGER.REQUEST_ID_CONFLICT\"");
        assertThat(rows(key)).isEqualTo(1);
    }

    @Test
    void illegalTransitionIsRefusedWithoutStoringAnything() throws Exception {
        String key = key("rcv");

        var response = stateChange(key, "req-x", "NONE", "FINANCED");

        assertThat(response.statusCode()).isEqualTo(422);
        assertThat(response.body()).contains("\"code\":\"LEDGER.ILLEGAL_TRANSITION\"");
        assertThat(rows(key)).isZero();
    }

    @Test
    void chainOutageIsAcceptedAndCaughtUpAfterRecovery() throws Exception {
        String key = key("doc");
        String hash = sha("delivery note");
        chain.setAvailable(false);

        var accepted = anchor(key, hash);
        var stateAccepted = stateChange(key("rcv"), "req-1", "NONE", "CREATED");

        assertThat(accepted.statusCode()).isEqualTo(202);
        assertThat(accepted.body()).contains("\"status\":\"PENDING\"", "\"attempts\":1",
                "\"lastErrorCode\":\"LEDGER.CHAIN_UNAVAILABLE\"");
        assertThat(stateAccepted.statusCode()).isEqualTo(202);
        assertThat(get("/api/ledger/anchors/" + key + "/verification?hash=" + hash).statusCode()).isEqualTo(503);

        // Not due yet: the first backoff is 1 s.
        assertThat(dispatcher.dispatchDue(10)).isZero();

        chain.setAvailable(true);
        clock.advance(Duration.ofSeconds(1));
        assertThat(dispatcher.dispatchDue(10)).isEqualTo(2);

        var message = get("/api/ledger/internal/messages/" + messageId(accepted));
        assertThat(message.body()).contains("\"status\":\"SUCCEEDED\"", "\"attempts\":2", "\"applied\":true");
        assertThat(get("/api/ledger/anchors/" + key + "/verification?hash=" + hash).body())
                .contains("\"status\":\"MATCH\"");
        assertThat(get("/api/ledger/history/" + key("rcv")).body()).contains("\"to\":\"CREATED\"");
    }

    @Test
    void stateChangesOfOneKeyReachTheChainInAcceptanceOrderAfterAnOutage() throws Exception {
        String key = key("rcv");
        chain.setAvailable(false);
        var created = stateChange(key, "req-1", "NONE", "CREATED");      // in backoff for 1 s
        assertThat(created.statusCode()).isEqualTo(202);

        chain.setAvailable(true);
        // Accepted while its predecessor is still pending: must wait, not race ahead and fail the CAS.
        var confirmed = stateChange(key, "req-2", "CREATED", "CONFIRMED");
        assertThat(confirmed.statusCode()).isEqualTo(202);
        assertThat(confirmed.body()).contains("\"status\":\"PENDING\"", "\"attempts\":0");
        assertThat(chain.writes()).as("successor not sent before its predecessor").isZero();

        clock.advance(Duration.ofSeconds(1));
        assertThat(dispatcher.dispatchDue(10)).as("only the predecessor is due").isEqualTo(1);
        assertThat(dispatcher.dispatchDue(10)).as("then the successor").isEqualTo(1);

        assertThat(get("/api/ledger/internal/messages/" + messageId(created)).body()).contains("\"status\":\"SUCCEEDED\"");
        assertThat(get("/api/ledger/internal/messages/" + messageId(confirmed)).body()).contains("\"status\":\"SUCCEEDED\"");
        assertThat(get("/api/ledger/history/" + key).body()).contains("\"to\":\"CREATED\"", "\"to\":\"CONFIRMED\"");
    }

    @Test
    void claimWithAStaleCounterLosesAndOnlyTheCurrentTokenRecordsAnOutcome() throws Exception {
        chain.setAvailable(false);
        long id = messageId(anchor(key("doc"), sha("fenced")));     // attempts = 1, due again in 1 s
        clock.advance(Duration.ofSeconds(1));
        var now = clock.instant();

        assertThat(repository.claim(id, 0, now, now.plusSeconds(60))).as("stale reader").isFalse();
        assertThat(repository.claim(id, 1, now, now.plusSeconds(60))).as("current reader").isTrue();
        assertThat(repository.claim(id, 1, now, now.plusSeconds(60))).as("same token twice").isFalse();
        assertThat(repository.markDead(id, 1, "X", "stale worker", now)).as("old token is fenced off").isFalse();
        assertThat(repository.markSucceeded(id, 2, "0xabc", 1, true, now)).isTrue();
    }

    @Test
    void replayNeverHandsOutATokenFromBeforeTheReplay() throws Exception {
        chain.setAvailable(false);
        long id = messageId(anchor(key("doc"), sha("replayed")));   // generation 1, attempts 1
        for (int i = 0; i < 2; i++) {                                // generations 2, 3: DEAD (max 3)
            clock.advance(Duration.ofSeconds(4));
            dispatcher.dispatchDue(10);
        }
        assertThat(repository.findById(id).orElseThrow().status()).isEqualTo(LedgerMessage.Status.DEAD);
        assertThat(repository.replay(id, clock.instant())).isTrue();  // attempts 0, generation 4

        var replayed = repository.findById(id).orElseThrow();
        assertThat(replayed.attempts()).isZero();
        assertThat(replayed.leaseGeneration()).isEqualTo(4);
        var now = clock.instant();
        // Tokens 1-3 were handed out by claims before the replay; 4 belongs to the replay itself, no worker holds it.
        for (long stale = 1; stale <= 3; stale++) {
            assertThat(repository.markDead(id, stale, "X", "paused worker", now)).as("token %d", stale).isFalse();
        }
        assertThat(repository.claim(id, 4, now, now.plusSeconds(60))).isTrue();   // token 5, attempt 1
        assertThat(repository.markDead(id, 1, "X", "paused worker", now)).as("attempt number is not a token").isFalse();
        assertThat(repository.markSucceeded(id, 5, "0xabc", 9, true, now)).isTrue();
    }

    @Test
    void identifiersAreCaseSensitiveLikeOnChain() throws Exception {
        String upper = key("DOC-A");
        String lower = upper.toLowerCase();
        String hash = sha("same content");

        var first = anchor(upper, hash);
        var second = anchor(lower, hash);
        var reqUpper = stateChange(key("rcv"), "REQ-A", "NONE", "CREATED");
        var reqLower = stateChange(key("rcv"), "req-a", "CREATED", "CONFIRMED");

        assertThat(first.statusCode()).isEqualTo(200);
        assertThat(second.statusCode()).isEqualTo(200);
        assertThat(second.body()).as("a different key, not a duplicate").contains("\"duplicate\":false");
        assertThat(messageId(second)).isNotEqualTo(messageId(first));
        assertThat(reqLower.statusCode()).as(reqLower.body()).isEqualTo(200);
        assertThat(messageId(reqLower)).isNotEqualTo(messageId(reqUpper));
        assertThat(chain.writes()).isEqualTo(4);
    }

    @Test
    void backoffDoublesThenTheMessageIsDeadLetteredAndCanBeReplayed() throws Exception {
        String key = key("doc");
        chain.setAvailable(false);
        long id = messageId(anchor(key, sha("contract")));          // attempt 1, next in 1 s

        clock.advance(Duration.ofSeconds(1));
        assertThat(dispatcher.dispatchDue(10)).isEqualTo(1);        // attempt 2, next in 2 s
        clock.advance(Duration.ofSeconds(1));
        assertThat(dispatcher.dispatchDue(10)).as("2 s backoff not over").isZero();
        clock.advance(Duration.ofSeconds(1));
        assertThat(dispatcher.dispatchDue(10)).isEqualTo(1);        // attempt 3 = max: dead

        assertThat(get("/api/ledger/internal/messages/" + id).body()).contains("\"status\":\"DEAD\"", "\"attempts\":3");
        assertThat(get("/api/ledger/internal/messages?status=DEAD&limit=500").body()).contains("\"messageId\":" + id + ",");
        clock.advance(Duration.ofHours(1));
        assertThat(dispatcher.dispatchDue(10)).as("dead messages are never retried on their own").isZero();

        chain.setAvailable(true);
        var replay = post("/api/ledger/internal/messages/" + id + "/replay", "");
        assertThat(replay.statusCode()).isEqualTo(200);
        assertThat(replay.body()).contains("\"status\":\"SUCCEEDED\"", "\"attempts\":1");
        assertThat(post("/api/ledger/internal/messages/" + id + "/replay", "").statusCode())
                .as("only DEAD can be replayed").isEqualTo(409);
    }

    @Test
    void ruleViolationOnChainIsFinalAndAnsweredTheSameWayEveryTime() throws Exception {
        String key = key("rcv");
        assertThat(stateChange(key, "req-1", "NONE", "CREATED").statusCode()).isEqualTo(200);

        // Someone expects CONFIRMED, but the chain says CREATED: compare-and-set fails.
        var stale = stateChange(key, "req-2", "CONFIRMED", "FINANCING_REQUESTED");
        var staleAgain = stateChange(key, "req-2", "CONFIRMED", "FINANCING_REQUESTED");

        assertThat(stale.statusCode()).isEqualTo(409);
        assertThat(stale.body()).contains("\"code\":\"LEDGER.STATE_MISMATCH\"");
        assertThat(staleAgain.statusCode()).isEqualTo(409);
        assertThat(staleAgain.body()).contains("\"code\":\"LEDGER.STATE_MISMATCH\"");
        assertThat(chain.writes()).as("the repeat is answered from the table").isEqualTo(2);
        assertThat(dispatcher.dispatchDue(10)).as("FAILED is never retried").isZero();
    }

    @Test
    void conflictingHashForAnAnchoredKeyIsRefusedBeforeTheChain() throws Exception {
        String key = key("doc");
        assertThat(anchor(key, sha("v1")).statusCode()).isEqualTo(200);

        var conflict = anchor(key, sha("v2"));

        assertThat(conflict.statusCode()).isEqualTo(409);
        assertThat(conflict.body()).contains("\"code\":\"LEDGER.HASH_CONFLICT\"");
        assertThat(rows(key)).isEqualTo(1);
        assertThat(chain.writes()).isEqualTo(1);
    }

    @Test
    void badInputIsRejectedWithTheCommonErrorShape() throws Exception {
        var zeroHash = anchor(key("doc"), "0".repeat(64));
        var shortHash = anchor(key("doc"), "abcd");
        var personalData = anchor("Zhang San, Beijing", sha("x"));

        assertThat(zeroHash.statusCode()).isEqualTo(400);
        assertThat(zeroHash.body()).contains("\"code\":\"COMMON.VALIDATION_FAILED\"");
        assertThat(shortHash.statusCode()).isEqualTo(400);
        assertThat(personalData.statusCode()).isEqualTo(400);
        assertThat(get("/api/ledger/internal/messages/999999999").statusCode()).isEqualTo(404);
    }

    @Test
    void readinessDoesNotDependOnTheChain() throws Exception {
        chain.setAvailable(false);

        var ready = get("/readyz");

        assertThat(ready.statusCode()).isEqualTo(200);
        assertThat(ready.body()).contains("\"status\":\"UP\"");
    }
}
