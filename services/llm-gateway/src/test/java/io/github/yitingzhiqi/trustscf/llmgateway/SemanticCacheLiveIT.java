package io.github.yitingzhiqi.trustscf.llmgateway;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import tools.jackson.databind.JsonNode;

/**
 * Pairs of questions through the whole gateway with real embeddings and a real judge. {@code first} came
 * with the judge's prompt, {@code second} and {@code third} decided which model judges, {@code fourth} was written
 * after that. About 50,000 tokens. Results: docs/eval/semantic-cache-2026-12-23.md.
 */
@Testcontainers
@EnabledIfSystemProperty(named = "trustscf.ai.live", matches = "true")
@EnabledIfEnvironmentVariable(named = "TRUSTSCF_DASHSCOPE_API_KEY", matches = ".*\\S.*")
@EnabledIfEnvironmentVariable(named = "TRUSTSCF_DEEPSEEK_API_KEY", matches = ".*\\S.*")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
    "trustscf.llm-gateway.rate-limit.enabled=false",
    "trustscf.llm-gateway.cache.semantic.callers=semantic-live",
    "trustscf.llm-gateway.cache.semantic.timeout=10s"
})
class SemanticCacheLiveIT {

    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:8.4.9-alpine").withExposedPorts(6379);

    @LocalServerPort
    int port;

    private final HttpClient http = HttpClient.newHttpClient();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.data.redis.host", REDIS::getHost);
        registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
    }

    @ParameterizedTest
    @ValueSource(strings = {"first", "second", "third", "fourth"})
    void neverReusesAnAnswerForAnotherQuestion(String set) throws Exception {
        JsonNode pairs;
        try (var file = SemanticCacheLiveIT.class.getResourceAsStream("/semantic/pairs.json")) {
            pairs = FakeUpstream.JSON.readTree(file).path(set);
        }
        List<String> statuses;
        try (var pool = Executors.newFixedThreadPool(6)) {
            for (var stored : pool.invokeAll(questions(set, pairs, "a"))) {
                assertThat(stored.get()).isEqualTo("miss");
            }
            Thread.sleep(3000); // vectors are stored in the background
            var asked = pool.invokeAll(questions(set, pairs, "b"));
            statuses = new ArrayList<>();
            for (var status : asked) {
                statuses.add(status.get());
            }
        }
        List<Integer> wrong = new ArrayList<>();
        List<Integer> missed = new ArrayList<>();
        int reworded = 0;
        for (int i = 0; i < pairs.size(); i++) {
            var pair = pairs.get(i);
            boolean hit = statuses.get(i).equals("semantic_hit");
            boolean same = pair.path("same").booleanValue();
            reworded += same ? 1 : 0;
            if (hit != same) {
                (hit ? wrong : missed).add(i);
            }
        }
        System.out.printf("[semantic cache] %s: reused %d of %d reworded, wrongly reused %d of %d different%n  missed (index) %s%n"
                + "  wrong (index) %s%n", set, reworded - missed.size(), reworded, wrong.size(), pairs.size() - reworded,
                missed, wrong);
        assertThat(wrong).isEmpty();
    }

    /** Each pair gets a context of its own, so only its two questions meet. */
    private List<Callable<String>> questions(String set, JsonNode pairs, String side) {
        var tasks = new ArrayList<Callable<String>>();
        for (int i = 0; i < pairs.size(); i++) {
            var body = FakeUpstream.JSON.createObjectNode().put("model", "qwen/qwen-flash").put("temperature", 0)
                    .put("max_tokens", 1).put("enable_thinking", false);
            var messages = body.putArray("messages");
            messages.addObject().put("role", "system").put("content", set + " " + i);
            messages.addObject().put("role", "user").put("content", pairs.get(i).path(side).stringValue());
            var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/v1/chat/completions"))
                    .header("Content-Type", "application/json").header("X-Caller-Id", "semantic-live")
                    .POST(HttpRequest.BodyPublishers.ofString(body.toString())).build();
            tasks.add(() -> http.send(request, HttpResponse.BodyHandlers.ofString()).headers()
                    .firstValue("X-Gateway-Cache").orElse("none"));
        }
        return tasks;
    }
}
