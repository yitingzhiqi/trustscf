package io.github.yitingzhiqi.trustscf.flink.iot;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class HttpLedgerClientTest {

    private static final String KEY = "IOT:dev:BATCH-00000:20261209T0800Z";
    private static final String HASH = "ab".repeat(32);

    private StubLedgerServer stub;
    private HttpLedgerClient client;

    @BeforeEach
    void start() throws Exception {
        stub = new StubLedgerServer();
        client = new HttpLedgerClient(new HttpLedgerClient.Config(stub.url() + "/", Duration.ofSeconds(2), 3,
                Duration.ofMillis(10)));
    }

    @AfterEach
    void stop() {
        client.close();
        stub.close();
    }

    @Test
    void anchorsAndReplaysIdempotently() {
        var first = client.anchor(KEY, HASH);
        assertThat(first.status()).isEqualTo(LedgerClient.AnchorOutcome.Status.SUCCEEDED);
        assertThat(first.messageId()).isEqualTo(1L);
        assertThat(first.txHash()).isEqualTo("0xabc");
        assertThat(client.anchor(KEY, HASH).status()).isEqualTo(LedgerClient.AnchorOutcome.Status.SUCCEEDED);
        assertThat(stub.anchors).containsEntry(KEY, HASH);
    }

    @Test
    void hashConflictIsAnOutcomeNotAnError() {
        client.anchor(KEY, HASH);
        var conflict = client.anchor(KEY, "cd".repeat(32));
        assertThat(conflict.status()).isEqualTo(LedgerClient.AnchorOutcome.Status.CONFLICT);
        assertThat(conflict.errorCode()).isEqualTo("LEDGER.HASH_CONFLICT");
    }

    @Test
    void retriesServerErrorsThenSucceeds() {
        stub.failNext(503, 2);
        assertThat(client.anchor(KEY, HASH).status()).isEqualTo(LedgerClient.AnchorOutcome.Status.SUCCEEDED);
        assertThat(stub.requests.get()).isEqualTo(3);
    }

    @Test
    void givesUpAfterMaxAttempts() {
        stub.failNext(500, 3);
        assertThatThrownBy(() -> client.anchor(KEY, HASH))
                .isInstanceOf(LedgerClient.LedgerUnavailableException.class);
        assertThat(stub.anchors).isEmpty();
    }

    @Test
    void otherClientErrorsAreRejectedWithoutRetry() {
        stub.failNext(400, 1);
        var outcome = client.anchor(KEY, HASH);
        assertThat(outcome.status()).isEqualTo(LedgerClient.AnchorOutcome.Status.REJECTED);
        assertThat(outcome.errorCode()).isEqualTo("SCRIPTED");
        assertThat(stub.requests.get()).isEqualTo(1);
    }

    @Test
    void unreachableLedgerIsUnavailable() {
        var dead = new HttpLedgerClient(new HttpLedgerClient.Config("http://127.0.0.1:1", Duration.ofMillis(200), 2,
                Duration.ofMillis(1)));
        assertThatThrownBy(() -> dead.anchor(KEY, HASH)).isInstanceOf(LedgerClient.LedgerUnavailableException.class);
        dead.close();
    }

    @Test
    void verifies() {
        assertThat(client.verify(KEY, HASH).status()).isEqualTo(LedgerClient.VerifyOutcome.Status.NOT_ANCHORED);
        client.anchor(KEY, HASH);
        assertThat(client.verify(KEY, HASH)).isEqualTo(
                new LedgerClient.VerifyOutcome(LedgerClient.VerifyOutcome.Status.MATCH, HASH));
        assertThat(client.verify(KEY, "cd".repeat(32)).status())
                .isEqualTo(LedgerClient.VerifyOutcome.Status.MISMATCH);
    }

    @Test
    void mapsPendingDeadAndFailedMessages() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String[] answer = new String[1];
        server.createContext("/api/ledger/anchors", ex -> {
            byte[] body = answer[0].getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(202, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        server.start();
        try (var c = HttpLedgerClient.factory(HttpLedgerClient.Config.of(
                "http://127.0.0.1:" + server.getAddress().getPort())).create()) {
            answer[0] = "{\"messageId\":5,\"status\":\"PENDING\",\"lastErrorCode\":\"LEDGER.CHAIN_UNAVAILABLE\"}";
            assertThat(c.anchor(KEY, HASH)).isEqualTo(new LedgerClient.AnchorOutcome(
                    LedgerClient.AnchorOutcome.Status.PENDING, 5L, null, "LEDGER.CHAIN_UNAVAILABLE"));
            answer[0] = "{\"messageId\":5,\"status\":\"DEAD\"}";
            assertThat(c.anchor(KEY, HASH).status()).isEqualTo(LedgerClient.AnchorOutcome.Status.DEAD);
            answer[0] = "{\"messageId\":5,\"status\":\"FAILED\",\"lastErrorCode\":\"LEDGER.HASH_CONFLICT\"}";
            assertThat(c.anchor(KEY, HASH).status()).isEqualTo(LedgerClient.AnchorOutcome.Status.CONFLICT);
            answer[0] = "not json";
            assertThat(c.anchor(KEY, HASH).status()).isEqualTo(LedgerClient.AnchorOutcome.Status.REJECTED);
        } finally {
            server.stop(0);
        }
    }
}
