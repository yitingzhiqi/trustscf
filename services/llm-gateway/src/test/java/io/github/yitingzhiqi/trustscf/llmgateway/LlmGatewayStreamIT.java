package io.github.yitingzhiqi.trustscf.llmgateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.github.yitingzhiqi.trustscf.common.ai.ChatRequest;
import io.github.yitingzhiqi.trustscf.common.ai.DefaultModelClient;
import io.github.yitingzhiqi.trustscf.common.ai.ModelClientException;
import io.github.yitingzhiqi.trustscf.common.ai.ModelClientProperties;
import io.github.yitingzhiqi.trustscf.common.ai.ModelClients;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** ModelClient → the real gateway on a real port → a vendor that waits between its chunks (T622, ADR-0046). */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"trustscf.llm-gateway.rate-limit.enabled=false",
            "trustscf.llm-gateway.cache.enabled=false"})
class LlmGatewayStreamIT {

    private static final CountDownLatch FIRST_WAS_READ = new CountDownLatch(1);
    private static final HttpServer VENDOR = vendor();

    @LocalServerPort
    int port;

    @DynamicPropertySource
    static void upstreamProperties(DynamicPropertyRegistry properties) {
        properties.add("trustscf.llm-gateway.qwen.base-url",
                () -> "http://127.0.0.1:" + VENDOR.getAddress().getPort() + "/v1");
        properties.add("trustscf.llm-gateway.qwen.api-key", () -> "synthetic-gateway-key");
    }

    @AfterAll
    static void stop() {
        VENDOR.stop(0);
    }

    @Test
    void textReachesTheCallerWhileTheVendorIsStillWriting() {
        List<String> pieces = new ArrayList<>();

        var result = client("qwen-plus").chatStream(ChatRequest.of("fixture"), piece -> {
            pieces.add(piece);
            // The vendor writes the rest only after this: a gateway that collected the answer would time out.
            FIRST_WAS_READ.countDown();
        });

        assertThat(pieces).containsExactly("first ", "second");
        assertThat(result.text()).isEqualTo("first second");
        assertThat(result.finishReason()).isEqualToIgnoringCase("stop");
        assertThat(result.usage().totalTokens()).isEqualTo(3);
    }

    @Test
    void aVendorThatStopsHalfwayIsAnErrorForTheCaller() {
        List<String> pieces = new ArrayList<>();
        var error = assertThrows(ModelClientException.class,
                () -> client("broken").chatStream(ChatRequest.of("fixture"), pieces::add));
        assertThat(error.kind()).isEqualTo(ModelClientException.Kind.UNAVAILABLE);
        assertThat(pieces).containsExactly("first ");
    }

    private DefaultModelClient client(String model) {
        var props = new ModelClientProperties();
        props.setMaxRetries(0);
        props.setTimeout(Duration.ofSeconds(10));
        props.getQwen().setChatModel(model);
        props.getGateway().setEnabled(true);
        props.getGateway().setBaseUrl("http://127.0.0.1:" + port);
        props.getGateway().setCallerId("integration");
        return ModelClients.create(props, null, null);
    }

    private static HttpServer vendor() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
            server.createContext("/", exchange -> {
                try (exchange) {
                    boolean broken = FakeUpstream.JSON.readTree(exchange.getRequestBody()).path("model").asString()
                            .equals("broken");
                    exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                    exchange.sendResponseHeaders(200, 0);
                    chunk(exchange, "[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"first \"}}]", "null");
                    if (broken || !FIRST_WAS_READ.await(5, TimeUnit.SECONDS)) {
                        return;
                    }
                    chunk(exchange, "[{\"index\":0,\"delta\":{\"content\":\"second\"},\"finish_reason\":\"stop\"}]", "null");
                    chunk(exchange, "[]", "{\"prompt_tokens\":2,\"completion_tokens\":1,\"total_tokens\":3}");
                    exchange.getResponseBody().write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            server.start();
            return server;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void chunk(HttpExchange exchange, String choices, String usage) throws IOException {
        exchange.getResponseBody().write(("data: {\"id\":\"c1\",\"object\":\"chat.completion.chunk\",\"created\":1765300000,"
                + "\"model\":\"qwen-plus\",\"choices\":" + choices + ",\"usage\":" + usage + "}\n\n")
                .getBytes(StandardCharsets.UTF_8));
        exchange.getResponseBody().flush();
    }
}
