package io.github.yitingzhiqi.trustscf.common.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/** Streaming against a server that really sends its answer piece by piece (T622). */
class ChatStreamTest {

    private interface Script {
        void write(HttpExchange exchange) throws IOException, InterruptedException;
    }

    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final List<JsonNode> requests = new CopyOnWriteArrayList<>();
    private HttpServer server;
    private volatile Script script;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setExecutor(executor);
        server.createContext("/", exchange -> {
            try (exchange) {
                requests.add(FakeProvider.JSON.readTree(exchange.getRequestBody()));
                script.write(exchange);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
        executor.shutdownNow();
    }

    private String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
    }

    private DefaultModelClient client() {
        ModelClientProperties props = new ModelClientProperties();
        props.setMaxRetries(0);
        props.setTimeout(Duration.ofSeconds(5));
        props.getQwen().setBaseUrl(url());
        return ModelClients.create(props, "test-key", null);
    }

    private static void open(HttpExchange exchange) throws IOException {
        exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
        exchange.sendResponseHeaders(200, 0);
    }

    private static void send(HttpExchange exchange, String data) throws IOException {
        exchange.getResponseBody().write(("data: " + data + "\n\n").getBytes(StandardCharsets.UTF_8));
        exchange.getResponseBody().flush();
    }

    private static String chunk(String content, String finishReason) {
        return """
                {"id":"c1","object":"chat.completion.chunk","created":1,"model":"qwen-plus-real","choices":[\
                {"index":0,"delta":{"content":%s},"finish_reason":%s}]}"""
                .formatted(FakeProvider.JSON.writeValueAsString(content),
                        finishReason == null ? "null" : "\"" + finishReason + "\"");
    }

    private static final String USAGE = """
            {"id":"c1","object":"chat.completion.chunk","created":1,"model":"qwen-plus-real","choices":[],\
            "usage":{"prompt_tokens":11,"completion_tokens":7,"total_tokens":18}}""";

    @Test
    void handsOverEachPieceBeforeTheNextOneIsWritten() throws Exception {
        CountDownLatch firstPieceSeen = new CountDownLatch(1);
        List<Boolean> inTime = new CopyOnWriteArrayList<>();
        script = exchange -> {
            open(exchange);
            send(exchange, chunk("验收合格后", null));
            // Only a client that passes pieces on at once gets here before the timeout.
            inTime.add(firstPieceSeen.await(3, TimeUnit.SECONDS));
            send(exchange, chunk(" 30 日内[1]。", null));
            send(exchange, chunk("", "stop"));
            send(exchange, USAGE);
            send(exchange, "[DONE]");
        };
        List<String> pieces = new ArrayList<>();
        Thread caller = Thread.currentThread();

        ChatResult result = client().chatStream(ChatRequest.of("付款期限？").withMaxTokens(42), text -> {
            assertThat(Thread.currentThread()).isSameAs(caller);
            pieces.add(text);
            firstPieceSeen.countDown();
        });

        assertThat(inTime).containsExactly(true);
        assertThat(pieces).containsExactly("验收合格后", " 30 日内[1]。");
        assertThat(result.text()).isEqualTo("验收合格后 30 日内[1]。");
        assertThat(result.finishReason()).isEqualTo("stop");
        assertThat(result.model()).isEqualTo("qwen-plus-real");
        assertThat(result.usage()).isEqualTo(new TokenUsage(11, 7));
        assertThat(result.latency()).isPositive();
        JsonNode sent = requests.getFirst();
        assertThat(sent.path("stream").asBoolean()).isTrue();
        assertThat(sent.path("stream_options").path("include_usage").asBoolean()).isTrue();
        assertThat(sent.path("max_tokens").asInt()).isEqualTo(42);
        assertThat(sent.path("enable_thinking").asBoolean(true)).isFalse();
    }

    @Test
    void reportsAnAnswerCutOffByTheTokenLimit() {
        script = exchange -> {
            open(exchange);
            send(exchange, chunk("half", "length"));
            send(exchange, "[DONE]");
        };
        assertThat(client().chatStream(ChatRequest.of("q"), text -> { }).truncated()).isTrue();
    }

    @Test
    void aStreamThatStopsWithoutFinishingIsAFailure() {
        script = exchange -> {
            open(exchange);
            send(exchange, chunk("half an answer", null));
        };
        List<String> pieces = new ArrayList<>();
        assertThatThrownBy(() -> client().chatStream(ChatRequest.of("q"), pieces::add))
                .isInstanceOfSatisfying(ModelClientException.class,
                        e -> assertThat(e.kind()).isEqualTo(ModelClientException.Kind.UNAVAILABLE));
        assertThat(pieces).containsExactly("half an answer");
    }

    @Test
    void anErrorEventInsideTheStreamIsUnavailableAndItsTextIsNotKept() {
        script = exchange -> {
            open(exchange);
            send(exchange, chunk("half", null));
            send(exchange, "{\"error\":{\"message\":\"vendor-detail\",\"type\":\"server_error\",\"code\":\"upstream_io\"}}");
        };
        assertThatThrownBy(() -> client().chatStream(ChatRequest.of("q"), text -> { }))
                .isInstanceOfSatisfying(ModelClientException.class, e -> {
                    assertThat(e.kind()).isEqualTo(ModelClientException.Kind.UNAVAILABLE);
                    assertThat(e).hasMessageNotContaining("vendor-detail");
                });
    }

    @Test
    void anHttpErrorKeepsItsKind() {
        script = exchange -> exchange.sendResponseHeaders(429, -1);
        assertThatThrownBy(() -> client().chatStream(ChatRequest.of("q"), text -> { }))
                .isInstanceOfSatisfying(ModelClientException.class, e -> {
                    assertThat(e.kind()).isEqualTo(ModelClientException.Kind.RATE_LIMITED);
                    assertThat(e.statusCode()).isEqualTo(429);
                });
    }

    @Test
    void aFailingListenerEndsTheCallAtOnce() {
        CountDownLatch stopped = new CountDownLatch(1);
        List<Boolean> beforeTheEnd = new CopyOnWriteArrayList<>();
        script = exchange -> {
            open(exchange);
            send(exchange, chunk("first", null));
            beforeTheEnd.add(stopped.await(3, TimeUnit.SECONDS));
        };
        IllegalStateException gone = new IllegalStateException("browser is gone");
        List<String> pieces = new ArrayList<>();
        assertThatThrownBy(() -> client().chatStream(ChatRequest.of("q"), text -> {
            pieces.add(text);
            throw gone;
        })).isSameAs(gone);
        stopped.countDown();
        assertThat(pieces).containsExactly("first");
        await(() -> beforeTheEnd.equals(List.of(true)));
    }

    private static void await(java.util.function.BooleanSupplier condition) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
        assertThat(condition.getAsBoolean()).isTrue();
    }

    @Test
    void claudeStreamsThroughTheSameMethod() {
        script = exchange -> {
            open(exchange);
            String[][] events = {
                {"message_start", """
                    {"type":"message_start","message":{"id":"m1","type":"message","role":"assistant",\
                    "model":"claude-haiku-5-5","content":[],"stop_reason":null,"stop_sequence":null,\
                    "usage":{"input_tokens":5,"output_tokens":1}}}"""},
                {"content_block_start", """
                    {"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}"""},
                {"content_block_delta", """
                    {"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"你"}}"""},
                {"content_block_delta", """
                    {"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"好"}}"""},
                {"content_block_stop", "{\"type\":\"content_block_stop\",\"index\":0}"},
                {"message_delta", """
                    {"type":"message_delta","delta":{"stop_reason":"end_turn","stop_sequence":null},\
                    "usage":{"output_tokens":3}}"""},
                {"message_stop", "{\"type\":\"message_stop\"}"}};
            for (String[] event : events) {
                exchange.getResponseBody().write(("event: " + event[0] + "\ndata: " + event[1] + "\n\n")
                        .getBytes(StandardCharsets.UTF_8));
            }
        };
        ModelClientProperties props = new ModelClientProperties();
        props.setMaxRetries(0);
        props.setDefaultChatProvider(ModelProvider.CLAUDE);
        props.getClaude().setBaseUrl(url().replace("/v1", ""));
        List<String> pieces = new ArrayList<>();
        ChatResult result = ModelClients.create(props, null, "test-key").chatStream(ChatRequest.of("q"), pieces::add);
        assertThat(pieces).containsExactly("你", "好");
        assertThat(result.text()).isEqualTo("你好");
        assertThat(result.finishReason()).isEqualTo("stop");
        assertThat(result.usage()).isEqualTo(new TokenUsage(5, 3));
    }

    @Test
    void aClientWithoutStreamingHandsOverTheWholeText() {
        ModelClient plain = new ModelClient() {
            @Override
            public ChatResult chat(ChatRequest request) {
                return new ChatResult("whole", ModelProvider.QWEN, "m", "stop", TokenUsage.NONE, Duration.ZERO);
            }

            @Override
            public EmbeddingResult embed(EmbeddingRequest request) {
                throw new UnsupportedOperationException();
            }

            @Override
            public ToolChatResult chatWithTools(ToolChatRequest request) {
                throw new UnsupportedOperationException();
            }

            @Override
            public RerankResult rerank(RerankRequest request) {
                throw new UnsupportedOperationException();
            }
        };
        List<String> pieces = new ArrayList<>();
        assertThat(plain.chatStream(ChatRequest.of("q"), pieces::add).text()).isEqualTo("whole");
        assertThat(pieces).containsExactly("whole");
    }
}
