package io.github.yitingzhiqi.trustscf.llmgateway;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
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

/** The wired application and the vector set commands on a real Redis (ADR-0049). */
@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
    "trustscf.llm-gateway.rate-limit.enabled=false",
    "trustscf.llm-gateway.cache.key-prefix=semantic-it",
    "trustscf.llm-gateway.cache.chat-ttl=60s",
    "trustscf.llm-gateway.cache.semantic.callers=knowledge"
})
class LlmGatewaySemanticCacheRedisIT {

    private static final String FIRST = "逾期还款的罚息怎么算？";
    private static final String REWORDED = "还款逾期后罚息如何计算？";
    private static final FakeUpstream UPSTREAM = new FakeUpstream(request -> FakeUpstream.Reply.json(200,
            request.path().endsWith("/embeddings")
                    ? "{\"data\":[{\"embedding\":[0.6,0.8,%s]}]}".formatted(
                            request.body().at("/input/0").stringValue().equals(FIRST) ? "0" : "0.1")
                    : request.body().path("model").stringValue().equals("deepseek-flash")
                            ? "{\"choices\":[{\"message\":{\"content\":\"SAME\"}}]}"
                            : "{\"choices\":[{\"message\":{\"content\":\"the answer\"}}]}"));

    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:8.4.9-alpine").withExposedPorts(6379);

    @LocalServerPort
    int port;

    @Autowired
    StringRedisTemplate redis;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.data.redis.host", REDIS::getHost);
        registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
        registry.add("trustscf.llm-gateway.qwen.base-url", () -> UPSTREAM.url("/v1"));
        registry.add("trustscf.llm-gateway.qwen.api-key", () -> "synthetic-key");
        registry.add("trustscf.llm-gateway.deepseek.base-url", () -> UPSTREAM.url("/v1"));
        registry.add("trustscf.llm-gateway.deepseek.api-key", () -> "synthetic-key");
    }

    @AfterAll
    static void closeUpstream() {
        UPSTREAM.close();
    }

    @Test
    void reusesAnAnswerThroughRedis(CapturedOutput output) throws Exception {
        assertThat(ask(FIRST)).isEqualTo("miss");
        String scope = null;
        for (int i = 0; i < 50 && scope == null; i++) {
            Thread.sleep(100);
            scope = redis.keys("semantic-it:semantic:*").stream().findFirst().orElse(null);
        }
        assertThat(scope).matches("semantic-it:semantic:cache:chat-r[0-9a-f]{8}:knowledge:[0-9a-f]{64}");
        assertThat(redis.getExpire(scope, TimeUnit.MILLISECONDS)).isBetween(50_000L, 60_000L);

        assertThat(ask(REWORDED)).isEqualTo("semantic_hit");
        assertThat(ask(FIRST)).isEqualTo("hit");
        assertThat(output.getAll()).contains("\"event\":\"semantic_cache\"", "\"result\":\"hit\"",
                "\"cache\":\"semantic_hit\"").doesNotContain(FIRST, REWORDED, "semantic_cache_unavailable");
    }

    @Test
    void vectorSetKeepsTheBestMatchesAndItsLimit() {
        var index = new RedisSemanticIndex(redis);
        assertThat(index.exists("s")).isFalse();
        for (int i = 0; i < 5; i++) {
            index.add("s", new float[]{1, i}, "answer-" + i, "问题 \"" + i + "\"", 3, Duration.ofSeconds(30));
        }
        assertThat(index.exists("s")).isTrue();
        var all = index.nearest("s", new float[]{1, 4}, 10);
        assertThat(all).hasSize(3);
        // The newest is never the one that is dropped.
        assertThat(all.getFirst().answerKey()).isEqualTo("answer-4");
        assertThat(all.getFirst().question()).isEqualTo("问题 \"4\"");
        assertThat(all.getFirst().similarity()).isBetween(0.99, 1.01);
        assertThat(index.nearest("s", new float[]{-1, -4}, 10).getLast().similarity()).isBetween(-1.01, -0.99);
        assertThat(index.nearest("s", new float[]{1, 4}, 1)).hasSize(1);
        index.remove("s", "answer-4");
        assertThat(index.nearest("s", new float[]{1, 4}, 10)).hasSize(2)
                .noneMatch(c -> c.answerKey().equals("answer-4"));
        assertThat(index.nearest("absent", new float[]{1, 4}, 10)).isEmpty();
    }

    private String ask(String question) throws Exception {
        String body = """
                {"model":"qwen/qwen-plus","temperature":0,"messages":[{"role":"user","content":"%s"}]}"""
                .formatted(question);
        try (var client = HttpClient.newHttpClient()) {
            var response = client.send(HttpRequest.newBuilder(
                    URI.create("http://127.0.0.1:" + port + "/v1/chat/completions"))
                    .header("Content-Type", "application/json").header("X-Caller-Id", "knowledge")
                    .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(response.body()).contains("the answer");
            return response.headers().firstValue("X-Gateway-Cache").orElseThrow();
        }
    }
}
