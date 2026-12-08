package io.github.yitingzhiqi.trustscf.spike.vm.ai;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Starts the app with the real Spring AI OpenAI auto-configuration, but points it at
 * an in-process stub that speaks the OpenAI chat-completions protocol. No external
 * model, key or network is needed, so this runs in {@code make verify}.
 */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
class VmAiApplicationTest {

    private static final List<String> RECEIVED_BODIES = new CopyOnWriteArrayList<>();
    private static final List<String> RECEIVED_AUTH = new CopyOnWriteArrayList<>();
    private static volatile int stubStatus = 200;
    private static final HttpServer STUB = startStub();

    @LocalServerPort
    int port;

    @DynamicPropertySource
    static void pointSpringAiAtStub(DynamicPropertyRegistry registry) {
        registry.add("spring.ai.openai.base-url", () -> "http://localhost:" + STUB.getAddress().getPort() + "/v1");
        registry.add("spring.ai.openai.api-key", () -> "test-key-not-a-secret");
        registry.add("spring.ai.retry.max-attempts", () -> "1");
    }

    @BeforeEach
    void reset() {
        RECEIVED_BODIES.clear();
        RECEIVED_AUTH.clear();
        stubStatus = 200;
    }

    @AfterAll
    static void stopStub() {
        STUB.stop(0);
    }

    @Test
    void chatClientRoundTripsThroughOpenAiProtocol() throws Exception {
        var response = get("/api/ask?q=" + URLEncoder.encode("What is a receivable?", StandardCharsets.UTF_8));

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).isEqualTo("A receivable is money owed to a supplier.");
        assertThat(RECEIVED_BODIES).hasSize(1);
        assertThat(RECEIVED_BODIES.getFirst())
                .contains("What is a receivable?")
                .contains("supply chain finance assistant")
                .contains("gpt-4o-mini");
        assertThat(RECEIVED_AUTH.getFirst()).isEqualTo("Bearer test-key-not-a-secret");
    }

    @Test
    void upstreamFailureSurfacesAsServerErrorInsteadOfFakeAnswer() throws Exception {
        stubStatus = 500;

        var response = get("/api/ask?q=hello");

        assertThat(response.statusCode()).isEqualTo(500);
        assertThat(response.body()).doesNotContain("receivable is money owed");
    }

    @Test
    void healthIsUp() throws Exception {
        assertThat(get("/actuator/health").body()).contains("\"status\":\"UP\"");
    }

    private HttpResponse<String> get(String path) throws IOException, InterruptedException {
        try (var http = HttpClient.newHttpClient()) {
            return http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).build(),
                    HttpResponse.BodyHandlers.ofString());
        }
    }

    private static HttpServer startStub() {
        try {
            var server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
            server.createContext("/v1/chat/completions", exchange -> {
                RECEIVED_BODIES.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                RECEIVED_AUTH.add(exchange.getRequestHeaders().getFirst("Authorization"));
                byte[] body;
                if (stubStatus == 200) {
                    body = """
                            {"id":"chatcmpl-stub","object":"chat.completion","created":1765000000,
                             "model":"gpt-4o-mini",
                             "choices":[{"index":0,"finish_reason":"stop",
                               "message":{"role":"assistant","content":"A receivable is money owed to a supplier."}}],
                             "usage":{"prompt_tokens":12,"completion_tokens":9,"total_tokens":21}}
                            """.getBytes(StandardCharsets.UTF_8);
                } else {
                    body = """
                            {"error":{"message":"stub upstream failure","type":"server_error"}}
                            """.getBytes(StandardCharsets.UTF_8);
                }
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(stubStatus, body.length);
                try (var out = exchange.getResponseBody()) {
                    out.write(body);
                }
            });
            server.start();
            return server;
        } catch (IOException e) {
            throw new IllegalStateException("Cannot start OpenAI stub", e);
        }
    }
}
