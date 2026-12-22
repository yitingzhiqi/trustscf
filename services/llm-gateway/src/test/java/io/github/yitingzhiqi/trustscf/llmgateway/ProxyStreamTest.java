package io.github.yitingzhiqi.trustscf.llmgateway;

import static io.github.yitingzhiqi.trustscf.llmgateway.FakeUpstream.JSON;
import static io.github.yitingzhiqi.trustscf.llmgateway.PromptRedactorTest.PHONE;
import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.WriteListener;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.util.unit.DataSize;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/** Streaming chat (T622, ADR-0046) against vendors that really write their answer piece by piece. */
class ProxyStreamTest {

    private interface Script {
        void write(HttpExchange exchange) throws IOException, InterruptedException;
    }

    private record Sent(String path, JsonNode body) {
    }

    private static final String USAGE = """
            {"id":"c1","model":"qwen-plus","choices":[],\
            "usage":{"prompt_tokens":1000,"completion_tokens":500,"total_tokens":1500}}""";

    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final Map<String, Script> vendors = new HashMap<>();
    private final List<Sent> sent = new CopyOnWriteArrayList<>();
    private final List<UsageRecord> rows = new ArrayList<>();
    private final Map<String, Long> charged = new HashMap<>();
    private final MemoryResponseCache memory = new MemoryResponseCache(Clock.systemUTC());
    private HttpServer server;
    private ProxyService service;
    private ProxyController controller;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setExecutor(executor);
        server.createContext("/", exchange -> {
            try (exchange) {
                String path = exchange.getRequestURI().getPath();
                sent.add(new Sent(path, JSON.readTree(exchange.getRequestBody())));
                vendors.get(path.split("/")[1]).write(exchange);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        server.start();
        String url = "http://127.0.0.1:" + server.getAddress().getPort();
        var properties = new GatewayProperties(Duration.ofSeconds(1), Duration.ofSeconds(3), DataSize.ofKilobytes(4),
                DataSize.ofKilobytes(8), new GatewayProperties.Provider(url + "/qwen", url + "/qwen", "key"),
                new GatewayProperties.Provider(url + "/deepseek", null, "key"),
                new GatewayProperties.Provider(url + "/openai", null, "key", "responses"), true,
                List.of(new GatewayProperties.Route(List.of(), "qwen/*", null, List.of("deepseek/backup"))),
                new GatewayProperties.CircuitBreakerSettings(2, 2, 50, Duration.ofSeconds(30), 1));
        service = new ProxyService(properties);
        var counters = new CallerRateLimiter() {
            @Override
            public Counters check(String requestKey, String tokenKey, int tokenLimit) {
                return new Counters(1, 0);
            }

            @Override
            public void charge(String tokenKey, long tokens) {
                charged.merge("tokens", tokens, Long::sum);
            }
        };
        var limits = new RateLimitSettings(true, "test", new RateLimitSettings.Limits(60, 100_000), Map.of());
        var prices = List.of(new BillingSettings.Price("qwen/qwen-plus", "CNY", new BigDecimal("0.8"),
                new BigDecimal("2")));
        controller = new ProxyController(service, JSON, properties,
                new CallerRateLimits(limits, counters, Clock.systemUTC()),
                new ResponseCaches(new CacheSettings(true, "test", Duration.ofHours(1), Duration.ofHours(1),
                        DataSize.ofKilobytes(8)), memory, Clock.systemUTC()),
                new PromptRedactor(JSON, true, PromptRedactor.DEFAULT_TYPES),
                Optional.of(new BillingUsage(new BillingSettings(true, 10, null, Set.of(), prices), rows::add,
                        Clock.systemUTC())));
    }

    @AfterEach
    void stop() {
        service.closeTransport();
        server.stop(0);
        executor.shutdownNow();
    }

    // ---- helpers -------------------------------------------------------------------------------

    private static void open(HttpExchange exchange) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", "text/event-stream;charset=UTF-8");
        exchange.sendResponseHeaders(200, 0);
    }

    private static void send(HttpExchange exchange, String... events) throws IOException {
        for (String event : events) {
            exchange.getResponseBody().write(("data: " + event + "\n\n").getBytes(StandardCharsets.UTF_8));
            exchange.getResponseBody().flush();
        }
    }

    private static Script stream(String... events) {
        return exchange -> {
            open(exchange);
            send(exchange, events);
        };
    }

    private static Script json(int status, String body) {
        return exchange -> {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
        };
    }

    private static String text(String content) {
        return delta("{\"content\":" + JSON.writeValueAsString(content) + "}", null);
    }

    private static String delta(String delta, String finishReason) {
        return "{\"id\":\"c1\",\"created\":7,\"model\":\"qwen-plus\",\"choices\":[{\"index\":0,\"delta\":" + delta
                + ",\"finish_reason\":" + (finishReason == null ? "null" : "\"" + finishReason + "\"") + "}]}";
    }

    private static ObjectNode request(String model, String content) {
        ObjectNode body = JSON.createObjectNode().put("model", model).put("stream", true);
        body.putArray("messages").addObject().put("role", "user").put("content", content);
        return body;
    }

    private MockHttpServletResponse call(ObjectNode body) throws IOException {
        return call(body, new MockHttpServletResponse());
    }

    private MockHttpServletResponse call(ObjectNode body, MockHttpServletResponse response) throws IOException {
        var request = new MockHttpServletRequest("POST", "/v1/chat/completions");
        request.addHeader("X-Caller-Id", "knowledge");
        request.setContent(body.toString().getBytes(StandardCharsets.UTF_8));
        controller.chat(request, response);
        return response;
    }

    private static List<String> events(MockHttpServletResponse response) {
        String body = new String(response.getContentAsByteArray(), StandardCharsets.UTF_8);
        return body.lines().filter(line -> line.startsWith("data: ")).map(line -> line.substring(6)).toList();
    }

    private static List<JsonNode> chunks(MockHttpServletResponse response) {
        return events(response).stream().filter(event -> !event.equals("[DONE]")).map(JSON::readTree)
                .map(JsonNode.class::cast).toList();
    }

    private static String joined(MockHttpServletResponse response, String pointer) {
        StringBuilder text = new StringBuilder();
        chunks(response).forEach(chunk -> text.append(chunk.at(pointer).asString("")));
        return text.toString();
    }

    private static String content(MockHttpServletResponse response) {
        return joined(response, "/choices/0/delta/content");
    }

    // ---- passing on ----------------------------------------------------------------------------

    @Test
    void passesEachChunkOnBeforeTheVendorWritesTheNext() throws Exception {
        var response = new MockHttpServletResponse();
        List<String> seenByCaller = new CopyOnWriteArrayList<>();
        vendors.put("qwen", exchange -> {
            open(exchange);
            exchange.getResponseBody().write(": keep-alive\n\n".getBytes(StandardCharsets.UTF_8));
            send(exchange, text("付款"));
            long deadline = System.nanoTime() + Duration.ofSeconds(2).toNanos();
            while (!content(response).equals("付款") && System.nanoTime() < deadline) {
                Thread.sleep(5);
            }
            seenByCaller.add(content(response));
            send(exchange, text("期限"), delta("{}", "stop"), USAGE, "[DONE]");
        });

        call(request("qwen/qwen-plus", "q"), response);

        assertThat(seenByCaller).containsExactly("付款");
        assertThat(content(response)).isEqualTo("付款期限");
        assertThat(events(response)).last().isEqualTo("[DONE]");
        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(response.getContentType()).startsWith("text/event-stream");
        assertThat(response.getHeader("X-Gateway-Served-Model")).isEqualTo("qwen/qwen-plus");
        assertThat(response.getHeader("X-Gateway-Attempts")).isEqualTo("1");
        assertThat(response.getHeader("X-Gateway-Cache")).isEqualTo("skip");
        assertThat(response.getHeader("X-Gateway-Redactions")).isEqualTo("0");
    }

    @Test
    void alwaysAsksTheVendorForUsageButPassesItOnOnlyWhenAsked() throws Exception {
        vendors.put("qwen", stream(text("ok"), delta("{}", "stop"), USAGE, "[DONE]"));
        assertThat(chunks(call(request("qwen/qwen-plus", "q")))).noneMatch(chunk -> chunk.has("usage"));

        ObjectNode asking = request("qwen/qwen-plus", "q");
        asking.putObject("stream_options").put("include_usage", true).put("other", 1);
        assertThat(chunks(call(asking))).last()
                .satisfies(chunk -> assertThat(chunk.at("/usage/total_tokens").intValue()).isEqualTo(1500));

        assertThat(sent).hasSize(2).allSatisfy(request ->
                assertThat(request.body().at("/stream_options/include_usage").booleanValue()).isTrue());
        assertThat(sent.getLast().body().at("/stream_options/other").intValue()).isEqualTo(1);
    }

    // ---- billing and quota ---------------------------------------------------------------------

    @Test
    void billsAndChargesFromTheLastChunk() throws Exception {
        vendors.put("qwen", stream(text("ok"), delta("{}", "stop"), USAGE, "[DONE]"));
        call(request("qwen/qwen-plus", "q"));
        assertThat(rows).singleElement().satisfies(row -> {
            assertThat(row.status()).isEqualTo(200);
            assertThat(row.tokens()).isEqualTo(new UsageRecord.Tokens(1000L, 500L, 1500L));
            assertThat(row.cost()).isEqualByComparingTo("0.0018");
            assertThat(row.usageMissing()).isFalse();
        });
        assertThat(charged).containsEntry("tokens", 1500L);
    }

    @Test
    void aStreamThatBreaksOffEndsWithAnErrorAndACostThatIsUnknownNotZero() throws Exception {
        vendors.put("qwen", stream(text("half an answer")));
        vendors.put("deepseek", stream(text("must not be asked"), delta("{}", "stop")));
        ObjectNode body = request("qwen/qwen-plus", "q").put("temperature", 0);

        var response = call(body);

        assertThat(content(response)).isEqualTo("half an answer");
        assertThat(events(response)).doesNotContain("[DONE]");
        assertThat(chunks(response).getLast().at("/error/code").stringValue()).isEqualTo("upstream_io");
        assertThat(sent).hasSize(1);
        assertThat(rows).singleElement().satisfies(row -> {
            assertThat(row.status()).isEqualTo(502);
            assertThat(row.usageMissing()).isTrue();
            assertThat(row.cost()).isNull();
            assertThat(row.tokens().total()).isNull();
        });
        // Not cached either: the next call goes to the vendor again.
        call(body);
        assertThat(sent.size()).isGreaterThan(1);
    }

    @Test
    void aVendorErrorInsideTheStreamIsNotRepeatedToTheCaller() throws Exception {
        vendors.put("qwen", stream(text("half"), "{\"error\":{\"message\":\"vendor-detail\"}}"));
        var response = call(request("qwen/qwen-plus", "q"));
        assertThat(events(response)).last().asString().contains("upstream_io").doesNotContain("vendor-detail");
    }

    @Test
    void theAnswerIsReadToItsEndAndBilledWhenTheCallerIsGone() throws Exception {
        vendors.put("qwen", stream(text("a"), text("b"), delta("{}", "stop"), USAGE, "[DONE]"));
        var gone = new MockHttpServletResponse() {
            @Override
            public ServletOutputStream getOutputStream() {
                return new ServletOutputStream() {
                    @Override
                    public void write(int b) throws IOException {
                        throw new IOException("Broken pipe");
                    }

                    @Override
                    public boolean isReady() {
                        return true;
                    }

                    @Override
                    public void setWriteListener(WriteListener listener) {
                        throw new UnsupportedOperationException();
                    }
                };
            }
        };
        ObjectNode body = request("qwen/qwen-plus", "q").put("temperature", 0);
        call(body, gone);
        assertThat(rows).singleElement().satisfies(row -> {
            assertThat(row.status()).isEqualTo(200);
            assertThat(row.tokens().total()).isEqualTo(1500L);
        });
        // Asking again costs nothing.
        assertThat(content(call(body))).isEqualTo("ab");
        assertThat(sent).hasSize(1);
    }

    // ---- fallback and circuit breaker ----------------------------------------------------------

    @Test
    void fallsBackAsLongAsNothingWasSent() throws Exception {
        for (Script failure : List.of(json(500, "{}"), stream(), stream("{\"error\":{\"message\":\"busy\"}}"))) {
            start();
            vendors.put("qwen", failure);
            vendors.put("deepseek", stream(text("from the backup"), delta("{}", "stop"), "[DONE]"));
            var response = call(request("qwen/qwen-plus", "q"));
            assertThat(content(response)).isEqualTo("from the backup");
            assertThat(response.getHeader("X-Gateway-Served-Model")).isEqualTo("deepseek/backup");
            assertThat(response.getHeader("X-Gateway-Attempts")).isEqualTo("2");
            stop0();
        }
    }

    private void stop0() {
        service.closeTransport();
        server.stop(0);
    }

    @Test
    void aVendorErrorBeforeTheStreamKeepsItsHttpStatus() throws Exception {
        vendors.put("qwen", json(400, "{\"error\":{\"code\":\"bad\"}}"));
        var response = call(request("qwen/qwen-plus", "q"));
        assertThat(response.getStatus()).isEqualTo(400);
        assertThat(response.getContentAsString()).contains("\"bad\"");
    }

    @Test
    void brokenStreamsOpenTheCircuit() throws Exception {
        vendors.put("qwen", stream(text("half")));
        vendors.put("deepseek", stream(text("backup"), delta("{}", "stop"), "[DONE]"));
        call(request("qwen/qwen-plus", "q"));
        call(request("qwen/qwen-plus", "q"));
        var third = call(request("qwen/qwen-plus", "q"));
        assertThat(third.getHeader("X-Gateway-Served-Model")).isEqualTo("deepseek/backup");
        assertThat(sent.stream().filter(request -> request.path().startsWith("/qwen"))).hasSize(2);
    }

    @Test
    void anOversizedStreamIsCutOff() throws Exception {
        String big = text("x".repeat(3000));
        vendors.put("qwen", exchange -> {
            open(exchange);
            send(exchange, text("start"));
            Thread.sleep(100);
            send(exchange, big, big, big, delta("{}", "stop"), "[DONE]");
        });
        var response = call(request("qwen/qwen-plus", "q"));
        assertThat(chunks(response).getLast().at("/error/code").stringValue()).isEqualTo("upstream_body_too_large");
    }

    // ---- redaction -----------------------------------------------------------------------------

    @Test
    void restoresPlaceholdersThatArriveInPieces() throws Exception {
        vendors.put("qwen", stream(text("请拨打 ["), text("PHO"), text("NE_1"), text("]，或看附录 [2]。["),
                text("PHONE_1]"), delta("{}", "stop"), USAGE, "[DONE]"));
        ObjectNode body = request("qwen/qwen-plus", "电话 " + PHONE).put("temperature", 0);

        var response = call(body);

        assertThat(content(response)).isEqualTo("请拨打 " + PHONE + "，或看附录 [2]。" + PHONE);
        assertThat(response.getHeader("X-Gateway-Redactions")).isEqualTo("1");
        assertThat(sent.getFirst().body().toString()).contains("[PHONE_1]").doesNotContain(PHONE);
        // No chunk ever shows part of a placeholder.
        assertThat(chunks(response)).allSatisfy(chunk ->
                assertThat(chunk.toString()).doesNotContain("PHO", "NE_1"));
        // Restored again from the cache, which holds placeholders only.
        assertThat(content(call(body))).isEqualTo(content(response));
        assertThat(sent).hasSize(1);
    }

    @Test
    void textThatOnlyLooksLikeAPlaceholderIsNotLost() throws Exception {
        vendors.put("qwen", stream(text("见 [PHONE_"), delta("{\"content\":\"1\"}", "length"), "[DONE]"));
        var response = call(request("qwen/qwen-plus", "电话 " + PHONE));
        assertThat(content(response)).isEqualTo("见 [PHONE_1");
    }

    @Test
    void restoresToolCallArgumentsAndAssemblesTheCall() throws Exception {
        vendors.put("qwen", stream(
                delta("""
                        {"role":"assistant","tool_calls":[{"index":0,"id":"call_1","type":"function",\
                        "function":{"name":"lookup","arguments":""}}]}""", null),
                delta("{\"tool_calls\":[{\"index\":0,\"function\":{\"arguments\":\"{\\\"phone\\\":\\\"[PHO\"}}]}", null),
                delta("{\"tool_calls\":[{\"index\":0,\"function\":{\"arguments\":\"NE_1]\\\"}\"}}]}", null),
                delta("{}", "tool_calls"), "[DONE]"));
        ObjectNode body = request("qwen/qwen-plus", "电话 " + PHONE).put("temperature", 0);
        var response = call(body);
        assertThat(joined(response, "/choices/0/delta/tool_calls/0/function/arguments"))
                .isEqualTo("{\"phone\":\"" + PHONE + "\"}");

        // The same question without stream is answered from the assembled completion.
        body.remove("stream");
        JsonNode whole = JSON.readTree(call(body).getContentAsByteArray());
        assertThat(sent).hasSize(1);
        assertThat(whole.at("/object").stringValue()).isEqualTo("chat.completion");
        assertThat(whole.at("/choices/0/finish_reason").stringValue()).isEqualTo("tool_calls");
        assertThat(whole.at("/choices/0/message/tool_calls/0/id").stringValue()).isEqualTo("call_1");
        assertThat(whole.at("/choices/0/message/tool_calls/0/function/name").stringValue()).isEqualTo("lookup");
        assertThat(whole.at("/choices/0/message/tool_calls/0/function/arguments").stringValue())
                .isEqualTo("{\"phone\":\"" + PHONE + "\"}");
    }

    // ---- cache and whole answers ---------------------------------------------------------------

    @Test
    void aWholeAnswerInTheCacheIsStreamedForFree() throws Exception {
        vendors.put("qwen", json(200, """
                {"id":"c9","created":7,"model":"qwen-plus","choices":[{"index":0,\
                "message":{"role":"assistant","content":"付款期限 30 日"},"finish_reason":"stop"}],\
                "usage":{"prompt_tokens":10,"completion_tokens":5,"total_tokens":15}}"""));
        ObjectNode body = request("qwen/qwen-plus", "q").put("temperature", 0);
        ObjectNode plain = body.deepCopy();
        plain.remove("stream");
        call(plain);

        body.putObject("stream_options").put("include_usage", true);
        var hit = call(body);

        assertThat(sent).hasSize(1);
        assertThat(hit.getHeader("X-Gateway-Cache")).isEqualTo("hit");
        assertThat(hit.getHeader("X-Gateway-Attempts")).isEqualTo("0");
        assertThat(hit.getContentType()).startsWith("text/event-stream");
        assertThat(content(hit)).isEqualTo("付款期限 30 日");
        assertThat(joined(hit, "/choices/0/finish_reason")).isEqualTo("stop");
        assertThat(chunks(hit).getLast().at("/usage/total_tokens").intValue()).isEqualTo(15);
        assertThat(events(hit)).last().isEqualTo("[DONE]");
        assertThat(rows.getLast().cost()).isEqualByComparingTo("0");
        assertThat(rows.getLast().cache()).isEqualTo("hit");
    }

    @Test
    void anAnswerTheAssemblerCannotRepresentIsNotCached() throws Exception {
        vendors.put("qwen", stream(delta("{\"content\":\"a\",\"audio\":{\"id\":1}}", "stop"), "[DONE]"));
        ObjectNode body = request("qwen/qwen-plus", "q").put("temperature", 0);
        call(body);
        call(body);
        assertThat(sent).hasSize(2);
    }

    @Test
    void openAiAnswersThroughTheResponsesApiArriveInOnePiece() throws Exception {
        vendors.put("openai", json(200, """
                {"id":"r1","model":"gpt-5.5","created_at":7,"status":"completed","output":[{"type":"message",\
                "content":[{"type":"output_text","text":"whole answer"}]}],\
                "usage":{"input_tokens":2,"output_tokens":3,"total_tokens":5}}"""));
        ObjectNode body = request("openai/gpt-5.5", "q");
        body.putObject("stream_options").put("include_usage", true);
        var response = call(body);
        assertThat(content(response)).isEqualTo("whole answer");
        assertThat(events(response)).last().isEqualTo("[DONE]");
        assertThat(sent).singleElement().satisfies(request -> {
            assertThat(request.path()).isEqualTo("/openai/responses");
            assertThat(request.body().has("stream")).isFalse();
        });
        assertThat(rows).singleElement().satisfies(row -> assertThat(row.tokens().total()).isEqualTo(5L));
    }

    @Test
    void anUnusableWholeAnswerIsAnErrorNotAnEmptyStream() throws Exception {
        vendors.put("qwen", json(200, "{\"unexpected\":true}"));
        var response = call(request("qwen/qwen-plus", "q"));
        assertThat(response.getStatus()).isEqualTo(502);
        assertThat(response.getContentAsString()).contains("upstream_invalid_response");
    }
}
