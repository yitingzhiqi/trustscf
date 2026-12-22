package io.github.yitingzhiqi.trustscf.llmgateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import io.micrometer.core.instrument.MeterRegistry;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

/** T616: a MySQL that stops answering neither fails model calls nor loses their usage rows. */
@Testcontainers
@DirtiesContext
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
    "trustscf.llm-gateway.billing.enabled=true",
    "trustscf.llm-gateway.rate-limit.enabled=false",
    "trustscf.llm-gateway.cache.enabled=false",
    "spring.datasource.hikari.connection-timeout=1000",
    "spring.datasource.hikari.data-source-properties.socketTimeout=1000"
})
class LlmGatewayUsageOutageMysqlIT {

    private static final FakeUpstream UPSTREAM = new FakeUpstream(request -> FakeUpstream.Reply.json(200, """
            {"usage":{"prompt_tokens":10,"completion_tokens":5,"total_tokens":15}}
            """));

    @Container
    static final MySQLContainer MYSQL = new MySQLContainer("mysql:8.4").withDatabaseName("trustscf_llm_gateway");

    @TempDir
    static Path spool;

    @LocalServerPort
    int port;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    MeterRegistry meters;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", MYSQL::getJdbcUrl);
        registry.add("spring.datasource.username", MYSQL::getUsername);
        registry.add("spring.datasource.password", MYSQL::getPassword);
        registry.add("trustscf.llm-gateway.billing.spool.directory", spool::toString);
        registry.add("trustscf.llm-gateway.qwen.base-url", () -> UPSTREAM.url("/v1"));
        registry.add("trustscf.llm-gateway.qwen.api-key", () -> "synthetic-outage-it-key");
    }

    @AfterAll
    static void closeUpstream() {
        UPSTREAM.close();
    }

    @Test
    void rowsOfAnOutageAreWrittenAfterRecoveryAndUnstorableRowsAreCounted() throws Exception {
        try (var client = HttpClient.newHttpClient()) {
            send(client, "qwen/before");
            await().untilAsserted(() -> assertThat(count()).isEqualTo(1));

            var docker = MYSQL.getDockerClient();
            docker.pauseContainerCmd(MYSQL.getContainerId()).exec();
            try {
                for (int index = 0; index < 5; index++) {
                    send(client, "qwen/during-" + index);
                }
                // The first row waits for the socket timeout; the others follow it to the spool.
                await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> assertThat(spooledRows()).isEqualTo(5));
            } finally {
                docker.unpauseContainerCmd(MYSQL.getContainerId()).exec();
            }

            await().atMost(Duration.ofSeconds(60)).untilAsserted(() -> assertThat(spooledRows()).isZero());
            assertThat(count()).isEqualTo(6);
            assertThat(jdbc.sql("SELECT COUNT(DISTINCT requested_model) FROM llm_usage_record")
                    .query(Long.class).single()).isEqualTo(6);
            assertThat(meters.get("llm.gateway.usage.dropped").counters()).allMatch(counter -> counter.count() == 0);

            // VARCHAR(128): MySQL refuses the row, and the next one is written as usual.
            send(client, "qwen/" + "x".repeat(200));
            send(client, "qwen/after");
            await().untilAsserted(() -> assertThat(count()).isEqualTo(7));
            assertThat(meters.get("llm.gateway.usage.dropped").tag("reason", "rejected").counter().count()).isEqualTo(1);
            assertThat(spooledRows()).isZero();
        }
    }

    private void send(HttpClient client, String model) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/v1/chat/completions"))
                .timeout(Duration.ofSeconds(5)).header("X-Caller-Id", "knowledge")
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString("""
                        {"model":"%s","messages":[{"role":"user","content":"hello"}]}
                        """.formatted(model))).build();
        assertThat(client.send(request, HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(200);
    }

    private long count() {
        return jdbc.sql("SELECT COUNT(*) FROM llm_usage_record").query(Long.class).single();
    }

    private double spooledRows() {
        return meters.get("llm.gateway.usage.spool.rows").gauge().value();
    }
}
