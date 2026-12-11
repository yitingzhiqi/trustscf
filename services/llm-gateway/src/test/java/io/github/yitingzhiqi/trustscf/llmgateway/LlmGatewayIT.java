package io.github.yitingzhiqi.trustscf.llmgateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.yitingzhiqi.trustscf.common.ai.AgentTools;
import io.github.yitingzhiqi.trustscf.common.ai.ChatRequest;
import io.github.yitingzhiqi.trustscf.common.ai.DefaultModelClient;
import io.github.yitingzhiqi.trustscf.common.ai.EmbeddingRequest;
import io.github.yitingzhiqi.trustscf.common.ai.ModelClientException;
import io.github.yitingzhiqi.trustscf.common.ai.ModelClientException.Kind;
import io.github.yitingzhiqi.trustscf.common.ai.ModelClientProperties;
import io.github.yitingzhiqi.trustscf.common.ai.ModelClients;
import io.github.yitingzhiqi.trustscf.common.ai.RerankRequest;
import io.github.yitingzhiqi.trustscf.common.ai.ToolChatRequest;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"trustscf.llm-gateway.rate-limit.enabled=false",
            "trustscf.llm-gateway.cache.enabled=false"})
class LlmGatewayIT {

    private static final String KEY = "synthetic-gateway-key";
    private static final String ANSWER = chatResponse("\"content\":\"ok\"", "stop");
    private static final String TOOL_CALL = chatResponse("""
            "content":null,"tool_calls":[{"id":"call_1","type":"function",
            "function":{"name":"lookup","arguments":"{}"}}]
            """, "tool_calls");
    private static final FakeUpstream UPSTREAM = new FakeUpstream(LlmGatewayIT::reply);
    private static final FakeUpstream BACKUP = new FakeUpstream(req -> FakeUpstream.Reply.json(200,
            chatResponse("\"content\":\"backup ok\"", "stop")));

    @LocalServerPort
    int port;

    @DynamicPropertySource
    static void upstreamProperties(DynamicPropertyRegistry properties) {
        properties.add("trustscf.llm-gateway.qwen.base-url", () -> UPSTREAM.url("/compatible/v1"));
        properties.add("trustscf.llm-gateway.qwen.rerank-base-url", () -> UPSTREAM.url("/rerank/v1"));
        properties.add("trustscf.llm-gateway.qwen.api-key", () -> KEY);
        properties.add("trustscf.llm-gateway.deepseek.base-url", () -> BACKUP.url("/v1"));
        properties.add("trustscf.llm-gateway.deepseek.api-key", () -> KEY);
        properties.add("trustscf.llm-gateway.routes[0].model", () -> "qwen/failover");
        properties.add("trustscf.llm-gateway.routes[0].fallbacks[0]", () -> "deepseek/deepseek-flash");
        properties.add("trustscf.llm-gateway.read-timeout", () -> "1s");
    }

    @AfterAll
    static void stopUpstream() {
        UPSTREAM.close();
        BACKUP.close();
    }

    @Test
    void callsChatTwoToolTurnsEmbeddingsAndRerankThroughRealGateway() {
        DefaultModelClient client = gatewayClient("qwen-plus");
        int previousRequests = UPSTREAM.requests().size();

        assertThat(client.chat(ChatRequest.of("fixture")).text()).isEqualTo("ok");
        var tools = new Fixtures();
        var result = client.chatWithTools(new ToolChatRequest(ChatRequest.of("fixture"),
                AgentTools.fromAnnotated(tools), 2));
        assertThat(result.text()).isEqualTo("ok");
        assertThat(result.modelTurns()).isEqualTo(2);
        assertThat(result.steps()).singleElement().satisfies(step -> assertThat(step.failed()).isFalse());
        assertThat(tools.calls.get()).isEqualTo(1);
        assertThat(client.embed(new EmbeddingRequest(List.of("fixture"), 64)).vectors())
                .singleElement().satisfies(vector -> assertThat(vector).hasSize(64));
        assertThat(client.rerank(RerankRequest.of("fixture", List.of("sample"))).results())
                .singleElement().satisfies(item -> assertThat(item.index()).isZero());

        assertThat(UPSTREAM.requests().stream().skip(previousRequests)).hasSize(5).allSatisfy(req -> {
            assertThat(req.authorization()).isEqualTo("Bearer " + KEY);
            assertThat(req.callerId()).isNull();
        });
        assertThat(UPSTREAM.requests().stream().skip(previousRequests).map(req -> req.body().path("model").asString()))
                .containsExactly("qwen-plus", "qwen-plus", "qwen-plus", "text-embedding-v4", "qwen3-rerank");
    }

    @Test
    void returnsOpenAiErrorForMalformedMultipartRequests() throws Exception {
        var request = HttpRequest.newBuilder(URI.create(gatewayUrl() + "/v1/chat/completions"))
                .timeout(Duration.ofSeconds(5))
                .header("X-Caller-Id", "integration")
                .header("Content-Type", "multipart/form-data")
                .POST(HttpRequest.BodyPublishers.ofString("fixture"))
                .build();
        try (var http = HttpClient.newHttpClient()) {
            var response = http.send(request, HttpResponse.BodyHandlers.ofByteArray());
            assertThat(response.statusCode()).isEqualTo(400);
            assertThat(FakeUpstream.JSON.readTree(response.body()).path("error").path("code").asString())
                    .isEqualTo("invalid_json");
        }
    }

    @ParameterizedTest
    @CsvSource({"rate-limited,RATE_LIMITED,429", "upstream-error,UNAVAILABLE,500", "slow,UNAVAILABLE,504"})
    void translatesUpstreamErrorsLikeADirectCall(String model, Kind expected, int gatewayStatus) {
        ModelClientProperties direct = new ModelClientProperties();
        direct.setMaxRetries(0);
        direct.setTimeout(Duration.ofMillis(500));
        direct.getQwen().setBaseUrl(UPSTREAM.url("/compatible/v1"));
        direct.getQwen().setChatModel(model);
        ChatRequest request = ChatRequest.of("fixture");

        var directError = assertThrows(ModelClientException.class,
                () -> ModelClients.create(direct, KEY, null).chat(request));
        var gatewayError = assertThrows(ModelClientException.class, () -> gatewayClient(model).chat(request));
        assertThat(directError.kind()).isEqualTo(expected);
        assertThat(gatewayError.kind()).isEqualTo(directError.kind());
        assertThat(gatewayError.statusCode()).isEqualTo(gatewayStatus);
    }

    @Test
    void returnsFallbackAfterQwen500ThroughModelClient() {
        int recorded = BACKUP.requests().size();
        assertThat(gatewayClient("failover").chat(ChatRequest.of("fixture")).text()).isEqualTo("backup ok");
        assertThat(BACKUP.requests().stream().skip(recorded)).singleElement().satisfies(req -> {
            assertThat(req.body().path("model").asString()).isEqualTo("deepseek-flash");
            assertThat(req.body().path("thinking").path("type").asString()).isEqualTo("disabled");
        });
    }

    @Test
    void finishesToolConversationWhenSecondTurnChangesProvider() {
        int recorded = BACKUP.requests().size();
        var tools = new Fixtures();
        var result = gatewayClient("failover").chatWithTools(new ToolChatRequest(ChatRequest.of("fixture"),
                AgentTools.fromAnnotated(tools), 2));

        assertThat(result.text()).isEqualTo("backup ok");
        assertThat(result.modelTurns()).isEqualTo(2);
        assertThat(result.steps()).singleElement().satisfies(step -> assertThat(step.failed()).isFalse());
        assertThat(tools.calls.get()).isEqualTo(1);
        assertThat(BACKUP.requests().stream().skip(recorded)).singleElement().satisfies(req -> {
            assertThat(req.body().path("model").asString()).isEqualTo("deepseek-flash");
            assertThat(req.body().path("messages").findValuesAsString("role")).contains("assistant", "tool");
        });
    }

    private DefaultModelClient gatewayClient(String model) {
        var props = new ModelClientProperties();
        props.setMaxRetries(0);
        props.setTimeout(Duration.ofSeconds(5));
        props.getQwen().setChatModel(model);
        props.getGateway().setEnabled(true);
        props.getGateway().setBaseUrl(gatewayUrl());
        props.getGateway().setCallerId("integration");
        return ModelClients.create(props, null, null);
    }

    private String gatewayUrl() {
        return "http://127.0.0.1:" + port;
    }

    private static FakeUpstream.Reply reply(FakeUpstream.Request req) {
        String model = req.body().path("model").asString();
        return switch (model) {
            case "rate-limited" -> new FakeUpstream.Reply(429, "application/json", "1", "{\"error\":{}}", 0);
            case "upstream-error" -> FakeUpstream.Reply.json(500, "{\"error\":{}}");
            case "failover" -> req.body().has("tools")
                    && !req.body().path("messages").findValuesAsString("role").contains("tool")
                    ? FakeUpstream.Reply.json(200, TOOL_CALL) : FakeUpstream.Reply.json(500, "{\"error\":{}}");
            case "slow" -> new FakeUpstream.Reply(200, "application/json", null, ANSWER, 2500);
            case "qwen-plus" -> FakeUpstream.Reply.json(200, req.body().has("tools")
                    && !req.body().path("messages").findValuesAsString("role").contains("tool") ? TOOL_CALL : ANSWER);
            case "text-embedding-v4" -> FakeUpstream.Reply.json(200, """
                    {"object":"list","data":[{"object":"embedding","index":0,"embedding":[%s0]}],
                     "model":"text-embedding-v4","usage":{"prompt_tokens":2,"total_tokens":2}}
                    """.formatted("0,".repeat(63)));
            case "qwen3-rerank" -> FakeUpstream.Reply.json(200, """
                    {"results":[{"index":0,"relevance_score":0.8}],"usage":{"total_tokens":3}}
                    """);
            default -> FakeUpstream.Reply.json(400, "{}");
        };
    }

    private static String chatResponse(String message, String reason) {
        return """
                {"id":"chat-1","object":"chat.completion","created":1765300000,"model":"qwen-plus",
                 "choices":[{"index":0,"message":{"role":"assistant",%s},"finish_reason":"%s"}],
                 "usage":{"prompt_tokens":2,"completion_tokens":1,"total_tokens":3}}
                """.formatted(message, reason);
    }

    static class Fixtures {
        private final AtomicInteger calls = new AtomicInteger();

        @Tool(description = "Return a synthetic fixture")
        public String lookup() {
            calls.incrementAndGet();
            return "fixture";
        }
    }
}
