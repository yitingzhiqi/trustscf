package io.github.yitingzhiqi.trustscf.llmgateway;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.MethodOrderer.OrderAnnotation;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers
@TestMethodOrder(OrderAnnotation.class)
@ExtendWith(OutputCaptureExtension.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
    "trustscf.llm-gateway.rate-limit.key-prefix=isolated:gateway",
    "trustscf.llm-gateway.rate-limit.defaults.requests-per-minute=3",
    "trustscf.llm-gateway.rate-limit.defaults.tokens-per-day=100"
})
class LlmGatewayRedisIT {

    private static final String KEY = "synthetic-it-upstream-key";
    private static final String PASSWORD = "synthetic-it-redis-password";
    private static final String PROMPT = "synthetic-it-prompt";
    private static final String RESPONSE = """
            {"usage":{"total_tokens":60},"content":"synthetic-it-response"}
            """;
    private static final FakeUpstream UPSTREAM = new FakeUpstream(req -> FakeUpstream.Reply.json(200,
            req.body().path("model").stringValue().equals("rpm") ? "{\"usage\":{\"total_tokens\":1}}" : RESPONSE));

    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:8.4.9-alpine")
            .withExposedPorts(6379).withCommand("redis-server", "--requirepass", PASSWORD);

    @LocalServerPort
    int port;

    @Autowired
    StringRedisTemplate redis;

    @Autowired
    RateLimitTestClock clock;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.data.redis.host", REDIS::getHost);
        registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
        registry.add("spring.data.redis.password", () -> PASSWORD);
        registry.add("trustscf.llm-gateway.qwen.base-url", () -> UPSTREAM.url("/v1"));
        registry.add("trustscf.llm-gateway.qwen.api-key", () -> KEY);
    }

    @AfterAll
    static void closeUpstream() {
        UPSTREAM.close();
    }

    @Test
    @Order(1)
    void enforcesRpmAndQuotaWithSharedRedisWindowsAndExpiringKeys() throws Exception {
        clock.set("2026-12-10T23:59:42.500Z");
        String minute = Long.toString(clock.instant().getEpochSecond() / 60);
        String rpmKey = "isolated:gateway:rl:req:rpm-caller:" + minute;
        String rpmTokens = "isolated:gateway:rl:tok:rpm-caller:20261210";
        String quotaKey = "isolated:gateway:rl:req:quota-caller:" + minute;
        String quotaTokens = "isolated:gateway:rl:tok:quota-caller:20261210";

        try (var client = HttpClient.newHttpClient()) {
            assertThat(send(client, "invalid-caller", true).statusCode()).isEqualTo(400);
            assertThat(redis.keys("isolated:gateway:rl:*")).isEmpty();

            for (int i = 0; i < 3; i++) {
                assertThat(send(client, "rpm-caller", false).statusCode()).isEqualTo(200);
            }
            var rpmRejected = send(client, "rpm-caller", false);
            assertThat(rpmRejected.statusCode()).isEqualTo(429);
            assertThat(FakeUpstream.JSON.readTree(rpmRejected.body()).path("error").path("code").stringValue())
                    .isEqualTo("rate_limited");
            assertThat(rpmRejected.headers().firstValue("X-RateLimit-Remaining-Tokens")).contains("97");
            assertThat(UPSTREAM.requests()).hasSize(3);
            assertThat(redis.opsForValue().get(rpmKey)).isEqualTo("4");
            assertThat(redis.getExpire(rpmKey, TimeUnit.SECONDS)).isBetween(110L, 120L);

            assertThat(send(client, "quota-caller", false).statusCode()).isEqualTo(200);
            assertThat(send(client, "quota-caller", false).statusCode()).isEqualTo(200);
            var rejected = send(client, "quota-caller", false);
            assertThat(rejected.statusCode()).isEqualTo(429);
            assertThat(FakeUpstream.JSON.readTree(rejected.body()).path("error").path("code").stringValue())
                    .isEqualTo("quota_exceeded");
            assertThat(rejected.headers().firstValue("Retry-After")).contains("18");
            assertThat(rejected.headers().firstValue("X-RateLimit-Remaining-Requests")).contains("1");
            assertThat(UPSTREAM.requests()).hasSize(5);
            assertThat(redis.opsForValue().get(quotaKey)).isEqualTo("2");
            assertThat(redis.opsForValue().get(quotaTokens)).isEqualTo("120");
            assertThat(redis.getExpire(quotaTokens, TimeUnit.SECONDS)).isBetween(172790L, 172800L);
            assertThat(redis.keys("isolated:gateway:rl:*")).containsExactlyInAnyOrder(rpmKey, rpmTokens, quotaKey, quotaTokens);
            clock.set("2026-12-11T00:00:00Z");
            assertThat(send(client, "quota-caller", false).statusCode()).isEqualTo(200);
            assertThat(send(client, "rpm-caller", false).statusCode()).isEqualTo(200);
        }
    }

    @Test
    @Order(2)
    void failsOpenWithinThreeSecondsWhenRedisStops(CapturedOutput output) throws Exception {
        try (var client = HttpClient.newHttpClient()) {
            var before = UPSTREAM.requests().size();
            REDIS.stop();
            long start = System.nanoTime();
            var response = send(client, "redis-outage", false);
            assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(3));
            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(response.body()).isEqualTo(RESPONSE);
            assertThat(UPSTREAM.requests()).hasSize(before + 1);
            assertThat(output.getAll()).contains("\"event\":\"rate_limit_unavailable\"", "\"phase\":\"check\"",
                    "\"rateLimit\":\"unavailable\"", "\"chargedTokens\":0")
                    .doesNotContain(KEY, PASSWORD, PROMPT, "synthetic-it-response");
        }
    }

    private HttpResponse<String> send(HttpClient client, String caller, boolean invalid) throws Exception {
        String model = invalid ? "claude/test" : caller.equals("rpm-caller") ? "qwen/rpm" : "qwen/test";
        var body = Map.of("model", model, "stream", false,
                "messages", List.of(Map.of("role", "user", "content", PROMPT)));
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/v1/chat/completions"))
                .header("Content-Type", "application/json").header("X-Caller-Id", caller)
                .timeout(Duration.ofSeconds(5))
                .POST(HttpRequest.BodyPublishers.ofString(FakeUpstream.JSON.writeValueAsString(body))).build();
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class ClockConfiguration {

        @Bean
        @Primary
        RateLimitTestClock testClock() {
            return new RateLimitTestClock();
        }
    }
}
