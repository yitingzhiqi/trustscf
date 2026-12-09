package io.github.yitingzhiqi.trustscf.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.yitingzhiqi.trustscf.ledger.api.Digest;
import io.github.yitingzhiqi.trustscf.ledger.chain.InMemoryLedgerService;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;

/**
 * The real background scheduler and the real clock: a write accepted during an outage reaches the
 * chain by itself once the chain is back, with nobody calling anything.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "trustscf.ledger.chain.mode=IN_MEMORY",
        "trustscf.ledger.dispatch.poll-interval=200ms",
        "trustscf.ledger.dispatch.initial-backoff=200ms",
        "trustscf.ledger.dispatch.max-backoff=400ms"})
@Import({TestContainersConfig.class, LedgerAutoRecoveryIT.FlakyChain.class})
class LedgerAutoRecoveryIT {

    @TestConfiguration(proxyBeanMethods = false)
    static class FlakyChain {

        @Bean
        @Primary
        FlakyLedgerService flakyLedger() {
            return new FlakyLedgerService(new InMemoryLedgerService());
        }
    }

    @LocalServerPort
    int port;

    @Autowired
    FlakyLedgerService chain;

    private final HttpClient http = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).build();

    @Test
    void acceptedDuringOutageIsWrittenAutomaticallyAfterRecovery() throws Exception {
        chain.setAvailable(false);
        String hash = Digest.sha256("telemetry batch 42".getBytes(StandardCharsets.UTF_8)).toHex();

        var accepted = http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/ledger/anchors"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(
                        "{\"businessKey\":\"BATCH-AUTO-42\",\"hash\":\"" + hash + "\"}"))
                .build(), HttpResponse.BodyHandlers.ofString());
        assertThat(accepted.statusCode()).isEqualTo(202);
        var idMatcher = Pattern.compile("\"messageId\":(\\d+)").matcher(accepted.body());
        assertThat(idMatcher.find()).isTrue();

        // Let a few retries fail while the chain is still down, then bring it back.
        Thread.sleep(600);
        chain.setAvailable(true);

        String status = "";
        Instant deadline = Instant.now().plus(Duration.ofSeconds(10));
        while (Instant.now().isBefore(deadline) && !status.contains("\"status\":\"SUCCEEDED\"")) {
            Thread.sleep(100);
            status = http.send(HttpRequest.newBuilder(
                    URI.create("http://localhost:" + port + "/api/ledger/internal/messages/" + idMatcher.group(1))).GET().build(),
                    HttpResponse.BodyHandlers.ofString()).body();
        }
        assertThat(status).contains("\"status\":\"SUCCEEDED\"", "\"applied\":true");
        assertThat(chain.writes()).isEqualTo(1);
    }
}
