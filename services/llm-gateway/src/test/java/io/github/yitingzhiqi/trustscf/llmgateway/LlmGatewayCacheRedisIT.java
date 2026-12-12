package io.github.yitingzhiqi.trustscf.llmgateway;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.MethodOrderer.OrderAnnotation;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import tools.jackson.databind.node.ObjectNode;

@Testcontainers
@TestMethodOrder(OrderAnnotation.class)
@ExtendWith(OutputCaptureExtension.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
    "trustscf.llm-gateway.rate-limit.enabled=false",
    "trustscf.llm-gateway.redaction.enabled=false",
    "trustscf.llm-gateway.cache.key-prefix=isolated:cache-it",
    "trustscf.llm-gateway.cache.chat-ttl=30s",
    "trustscf.llm-gateway.cache.embedding-ttl=80s"
})
class LlmGatewayCacheRedisIT {

    private static final String KEY = "synthetic-cache-it-upstream-key";
    private static final String PASSWORD = "synthetic-cache-it-redis-password";
    private static final String PROMPT = "synthetic-cache-it-prompt";
    private static final String RESPONSE_MARKER = "synthetic-cache-it-response";
    private static final String PREFIX = "isolated:cache-it";
    private static final String EMBED = "/embeddings";
    private static final String CHAT = "/chat/completions";
    private static final String HEADER = "X-Gateway-Cache";
    private static final String RESPONSE = """
            {"usage":{"total_tokens":4},"content":"%s"}
            """.formatted(RESPONSE_MARKER);
    private static final String EMBEDDING = """
            {"model":"qwen/test","input":"%s"}""".formatted(PROMPT);
    private static final String CHAT_BODY = """
            {"model":"qwen/test","temperature":0,"messages":[{"role":"user","content":"%s"}]}""".formatted(PROMPT);
    private static final FakeUpstream UPSTREAM = new FakeUpstream(req ->
            FakeUpstream.Reply.json(req.body().path("model").stringValue().equals("error") ? 503 : 200, RESPONSE));

    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:8.4.9-alpine")
            .withExposedPorts(6379).withCommand("redis-server", "--requirepass", PASSWORD);

    @LocalServerPort
    int port;

    @Autowired
    StringRedisTemplate redis;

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
    void persistsResponsesWithCallerIsolationKeyPrefixAndEndpointTtls(CapturedOutput output) throws Exception {
        try (var client = HttpClient.newHttpClient()) {
            int before = UPSTREAM.requests().size();
            var first = send(client, EMBED, "caller-a", EMBEDDING);
            assertThat(first.headers().firstValue(HEADER)).contains("miss");
            var hit = send(client, EMBED, "caller-a", EMBEDDING);
            assertThat(hit.headers().firstValue(HEADER)).contains("hit");
            assertThat(hit.headers().firstValue("X-Gateway-Attempts")).contains("0");
            assertThat(hit.headers().firstValue("X-Gateway-Served-Model")).contains("qwen/test");
            assertThat(hit.body()).isEqualTo(first.body());
            assertThat(UPSTREAM.requests()).hasSize(before + 1);
            assertThat(send(client, EMBED, "caller-b", EMBEDDING).headers().firstValue(HEADER)).contains("miss");
            assertThat(send(client, CHAT, "caller-a", CHAT_BODY).headers().firstValue(HEADER)).contains("miss");
            assertThat(send(client, CHAT, "caller-a", CHAT_BODY).headers().firstValue(HEADER)).contains("hit");
            assertThat(UPSTREAM.requests()).hasSize(before + 3);

            String a = key(EMBED, "caller-a", EMBEDDING);
            String b = key(EMBED, "caller-b", EMBEDDING);
            String chat = key(CHAT, "caller-a", CHAT_BODY);
            assertThat(redis.keys(PREFIX + ":cache:*")).containsExactlyInAnyOrder(a, b, chat);
            assertThat(a).matches("isolated:cache-it:cache:embeddings:caller-a:[0-9a-f]{64}");
            assertThat(redis.getExpire(a, TimeUnit.MILLISECONDS)).isBetween(75_000L, 80_000L);
            assertThat(redis.getExpire(chat, TimeUnit.MILLISECONDS)).isBetween(25_000L, 30_000L);
            assertStoredResponse(redis.opsForValue().get(a));
            assertThat(output.getAll()).contains("\"cache\":\"hit\"", "\"chargedTokens\":0")
                    .doesNotContain(PROMPT, KEY, PASSWORD, RESPONSE_MARKER, a, b, chat);
        }
    }

    @Test
    @Order(2)
    void invalidRecordIsDeletedAndEligibleResponseRefillsIt(CapturedOutput output) throws Exception {
        try (var client = HttpClient.newHttpClient()) {
            int before = UPSTREAM.requests().size();
            String key = key(EMBED, "repair", EMBEDDING);
            redis.opsForValue().set(key, "{bad-json");
            var forwarded = send(client, EMBED, "repair", EMBEDDING);
            assertThat(forwarded.statusCode()).isEqualTo(200);
            assertThat(forwarded.headers().firstValue(HEADER)).contains("unavailable");
            assertStoredResponse(redis.opsForValue().get(key));
            assertThat(send(client, EMBED, "repair", EMBEDDING).headers().firstValue(HEADER)).contains("hit");
            assertThat(UPSTREAM.requests()).hasSize(before + 1);

            String errorBody = EMBEDDING.replace("qwen/test", "qwen/error");
            String errorKey = key(EMBED, "repair", errorBody);
            redis.opsForValue().set(errorKey, "{}");
            var error = send(client, EMBED, "repair", errorBody);
            assertThat(error.statusCode()).isEqualTo(503);
            assertThat(error.headers().firstValue(HEADER)).contains("unavailable");
            assertThat(redis.hasKey(errorKey)).isFalse();
            assertThat(output.getAll()).contains("\"event\":\"cache_unavailable\"", "\"phase\":\"lookup\"",
                    "\"cache\":\"unavailable\"").doesNotContain(PROMPT, KEY, PASSWORD, key, errorKey);
        }
    }

    @Test
    @Order(3)
    void failsOpenWithinThreeSecondsAfterRedisStops(CapturedOutput output) throws Exception {
        try (var client = HttpClient.newHttpClient()) {
            int before = UPSTREAM.requests().size();
            REDIS.stop();
            long start = System.nanoTime();
            var response = send(client, EMBED, "outage", EMBEDDING);
            assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(3));
            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(response.body()).isEqualTo(RESPONSE.getBytes(StandardCharsets.UTF_8));
            assertThat(response.headers().firstValue(HEADER)).contains("unavailable");
            assertThat(UPSTREAM.requests()).hasSize(before + 1);
            assertThat(output.getAll()).contains("\"event\":\"cache_unavailable\"", "\"phase\":\"lookup\"",
                    "\"cache\":\"unavailable\"").doesNotContain(PROMPT, KEY, PASSWORD, RESPONSE_MARKER);
        }
    }

    private static void assertStoredResponse(String raw) {
        assertThat(raw).isNotNull().doesNotContain(PROMPT, EMBEDDING);
        var value = FakeUpstream.JSON.readTree(raw);
        assertThat(value.propertyNames()).containsExactlyInAnyOrder("status", "contentType", "servedModel", "body",
                "createdAt");
        assertThat(value.path("status").intValue()).isEqualTo(200);
        assertThat(value.path("contentType").stringValue()).isEqualTo("application/json");
        assertThat(value.path("servedModel").stringValue()).isEqualTo("qwen/test");
        assertThat(Base64.getDecoder().decode(value.path("body").stringValue()))
                .isEqualTo(RESPONSE.getBytes(StandardCharsets.UTF_8));
        assertThat(Instant.parse(value.path("createdAt").stringValue())).isBeforeOrEqualTo(Instant.now());
    }

    private static String key(String endpoint, String caller, String body) {
        return CacheKeys.key(PREFIX, endpoint, caller, (ObjectNode) FakeUpstream.JSON.readTree(body));
    }

    private HttpResponse<byte[]> send(HttpClient client, String endpoint, String caller, String body) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/v1" + endpoint))
                .header("Content-Type", "application/json").header("X-Caller-Id", caller)
                .timeout(Duration.ofSeconds(5)).POST(HttpRequest.BodyPublishers.ofString(body)).build();
        return client.send(request, HttpResponse.BodyHandlers.ofByteArray());
    }
}
