package io.github.yitingzhiqi.trustscf.llmgateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.util.unit.DataSize;
import tools.jackson.databind.node.ObjectNode;

class ProxyControllerTest {

    private static final int RESPONSE_LIMIT = 1024;
    private static final String CHAT = "/v1/chat/completions";
    private static final String EMBED = "/v1/embeddings";
    private static final String RERANK = "/v1/reranks";
    private static final String CALLER = "agent:test";
    private static final String UPSTREAM_KEY = "synthetic-upstream-credential";
    private static final String CLIENT_KEY = "synthetic-client-credential";
    private static final String PROMPT = "synthetic-private-prompt";
    private static final String ANSWER = """
            {"response":"synthetic-private-response","usage":{"prompt_tokens":2,"completion_tokens":3,"total_tokens":5}}
            """;
    private static final String REQUEST = """
            {"model":"QwEn/model/revision","stream":false,"messages":[{"role":"user","content":"%s"}],
             "tools":[{"type":"function","function":{"name":"fixture"}}],"tool_choice":"auto","enable_thinking":false,
             "thinking":{"type":"disabled"},"max_completion_tokens":12,"reasoning_effort":"low","extension":null,
             "precise_value":0.1234567890123456789}
            """.formatted(PROMPT);

    @ParameterizedTest
    @MethodSource("routes")
    void rewritesOnlyModelAndUsesGatewayCredentials(String path, String providerModel, String upstreamPath)
            throws Exception {
        try (FakeUpstream upstream = new FakeUpstream(req -> FakeUpstream.Reply.json(200, ANSWER))) {
            var body = (ObjectNode) FakeUpstream.JSON.readTree(REQUEST);
            body.put("model", providerModel);
            send(mvc(upstream.url(""), UPSTREAM_KEY, Duration.ofSeconds(2)), path, body.toString(), CALLER)
                    .andExpect(status().isOk()).andExpect(content().string(ANSWER))
                    .andExpect(header().string("Content-Type", "application/json"));
            var request = upstream.requests().getFirst();
            body.put("model", providerModel.substring(providerModel.indexOf('/') + 1));
            assertThat(upstream.requests()).hasSize(1);
            assertThat(request.path()).isEqualTo(upstreamPath);
            assertThat(request.body()).isEqualTo(body);
            assertThat(request.authorization()).isEqualTo("Bearer " + UPSTREAM_KEY);
            assertThat(request.callerId()).isNull();
        }
    }

    static Stream<Arguments> routes() {
        return Stream.of(
                Arguments.of(CHAT, "QwEn/model/revision", "/qwen/chat/completions"),
                Arguments.of(CHAT, "deepseek/model", "/deepseek/chat/completions"),
                Arguments.of(CHAT, "openai/model", "/openai/chat/completions"),
                Arguments.of(EMBED, "qwen/model", "/qwen/embeddings"),
                Arguments.of(EMBED, "openai/model", "/openai/embeddings"),
                Arguments.of(RERANK, "qwen/model", "/qwen-rerank/reranks"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "bad caller!", "abcdefghijklmnopqrstuvwxyzabcdefghijklmnopqrstuvwxyzabcdefghijklm"})
    void rejectsMissingOrInvalidCaller(String caller) throws Exception {
        MockMvc mvc = mvc("http://127.0.0.1:1", UPSTREAM_KEY, Duration.ofSeconds(1));
        expectError(send(mvc, CHAT, REQUEST, caller.isEmpty() ? null : caller), 401, "invalid_caller_id");
    }

    @ParameterizedTest
    @MethodSource("invalidRequests")
    void rejectsBadRequest(String path, String body, String code) throws Exception {
        MockMvc mvc = mvc("http://127.0.0.1:1", UPSTREAM_KEY, Duration.ofSeconds(1));
        expectError(send(mvc, path, body, CALLER), 400, code);
    }

    static Stream<Arguments> invalidRequests() {
        return Stream.of(
                Arguments.of(CHAT, "{", "invalid_json"),
                Arguments.of(CHAT, "{\"model\":\"qwen/name\"} {}", "invalid_json"),
                Arguments.of(CHAT, "[]", "invalid_json"),
                Arguments.of(CHAT, "{}", "invalid_model"),
                Arguments.of(CHAT, "{\"model\":2}", "invalid_model"),
                Arguments.of(CHAT, "{\"model\":\"bare\"}", "invalid_model"),
                Arguments.of(CHAT, "{\"model\":\"/name\"}", "invalid_model"),
                Arguments.of(CHAT, "{\"model\":\"qwen/\"}", "invalid_model"),
                Arguments.of(CHAT, "{\"model\":\"unknown/name\"}", "unknown_provider"),
                Arguments.of(EMBED, "{\"model\":\"deepseek/name\"}", "provider_unsupported"),
                Arguments.of(RERANK, "{\"model\":\"openai/name\"}", "provider_unsupported"),
                Arguments.of(EMBED, "{\"model\":\"qwen/name\",\"stream\":true}", "stream_unsupported"));
    }

    @Test
    void explainsThatClaudeIsUnsupported() throws Exception {
        var result = expectError(send(mvc("http://127.0.0.1:1", UPSTREAM_KEY, Duration.ofSeconds(1)), CHAT,
                "{\"model\":\"claude/name\"}", CALLER), 400, "provider_unsupported");
        assertThat(FakeUpstream.JSON.readTree(result.andReturn().getResponse().getContentAsByteArray())
                .path("error").path("message").asString()).isEqualTo("Claude is not supported by the gateway yet (T401)");
    }

    @Test
    void rejectsBodyOverTheLimitAndAcceptsTheExactLimit() throws Exception {
        try (FakeUpstream upstream = new FakeUpstream(req -> FakeUpstream.Reply.json(200, ANSWER))) {
            String minimum = "{\"model\":\"qwen/model\"}";
            String atLimit = minimum + " ".repeat(1024 - minimum.length());
            MockMvc mvc = mvc(upstream.url(""), UPSTREAM_KEY, Duration.ofSeconds(2));
            send(mvc, CHAT, atLimit, CALLER).andExpect(status().isOk());
            expectError(send(mvc, CHAT, atLimit + " ", CALLER), 413, "body_too_large");
            assertThat(upstream.requests()).hasSize(1);
        }
    }

    @Test
    void passesThroughUpstreamBodyAtTheExactLimit() throws Exception {
        String body = ANSWER + " ".repeat(RESPONSE_LIMIT - ANSWER.length());
        try (FakeUpstream upstream = new FakeUpstream(req -> FakeUpstream.Reply.json(200, body))) {
            send(mvc(upstream.url(""), UPSTREAM_KEY, Duration.ofSeconds(2)), CHAT, REQUEST, CALLER)
                    .andExpect(status().isOk()).andExpect(content().string(body));
        }
    }

    @Test
    void rejectsOversizedUpstreamBodyAndLogsOneFailure() throws Exception {
        String body = "upstream-marker" + " ".repeat(RESPONSE_LIMIT + 1 - "upstream-marker".length());
        var logger = (Logger) LoggerFactory.getLogger(ProxyController.class);
        var capture = new ListAppender<ILoggingEvent>();
        capture.start();
        logger.addAppender(capture);
        try (FakeUpstream upstream = new FakeUpstream(req -> FakeUpstream.Reply.json(200, body))) {
            var result = expectError(
                    send(mvc(upstream.url(""), UPSTREAM_KEY, Duration.ofSeconds(2)), CHAT, REQUEST, CALLER),
                    502, "upstream_body_too_large");
            assertThat(result.andReturn().getResponse().getContentAsString()).doesNotContain("upstream-marker");
            assertThat(capture.list).singleElement().satisfies(event -> {
                assertThat(event.getLevel().toString()).isEqualTo("INFO");
                var fields = event.getKeyValuePairs().stream().collect(Collectors.toMap(kv -> kv.key, kv -> kv.value));
                assertThat(fields).containsEntry("status", 502);
            });
        } finally {
            logger.detachAppender(capture);
        }
    }

    @Test
    void rejectsProviderWithoutAKey() throws Exception {
        expectError(send(mvc("http://127.0.0.1:1", "", Duration.ofSeconds(1)), CHAT, REQUEST, CALLER),
                503, "provider_unavailable");
    }

    @Test
    void translatesUnreachableUpstream() throws Exception {
        int closedPort;
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            closedPort = socket.getLocalPort();
        }
        expectError(send(mvc("http://127.0.0.1:" + closedPort, UPSTREAM_KEY, Duration.ofSeconds(1)),
                CHAT, REQUEST, CALLER), 502, "upstream_io");
    }

    @Test
    void timesOutWhileReadingUpstreamBody() throws Exception {
        try (FakeUpstream upstream = new FakeUpstream(req ->
                new FakeUpstream.Reply(200, "application/json", null, ANSWER, 3000))) {
            expectError(send(mvc(upstream.url(""), UPSTREAM_KEY, Duration.ofMillis(300)), CHAT, REQUEST, CALLER),
                    504, "upstream_timeout");
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {429, 500})
    void preservesUpstreamErrorStatusBodyAndContentType(int upstreamStatus) throws Exception {
        String errorBody = "upstream error details\n";
        try (FakeUpstream upstream = new FakeUpstream(req ->
                new FakeUpstream.Reply(upstreamStatus, "text/plain; charset=UTF-8", "13", errorBody, 0))) {
            var result = send(mvc(upstream.url(""), UPSTREAM_KEY, Duration.ofSeconds(2)), CHAT, REQUEST, CALLER)
                    .andExpect(status().is(upstreamStatus)).andExpect(content().string(errorBody))
                    .andExpect(header().string("Content-Type", "text/plain; charset=UTF-8"));
            if (upstreamStatus == 429) {
                result.andExpect(header().string("Retry-After", "13"));
            } else {
                result.andExpect(header().doesNotExist("Retry-After"));
            }
        }
    }

    @Test
    void logsOnlyStructuredMetadataAndTokenCountsOncePerRequest() throws Exception {
        var logger = (Logger) LoggerFactory.getLogger(ProxyController.class);
        var capture = new ListAppender<ILoggingEvent>();
        capture.start();
        logger.addAppender(capture);
        try (FakeUpstream upstream = new FakeUpstream(req -> FakeUpstream.Reply.json(200, ANSWER))) {
            MockMvc mvc = mvc(upstream.url(""), UPSTREAM_KEY, Duration.ofSeconds(2));
            send(mvc, CHAT, REQUEST, CALLER).andExpect(status().isOk());
            send(mvc, CHAT, REQUEST, null).andExpect(status().isUnauthorized());

            assertThat(capture.list).hasSize(2).allSatisfy(event -> {
                assertThat(event.getLevel().toString()).isEqualTo("INFO");
                assertThat(event.getFormattedMessage() + event.getKeyValuePairs())
                        .doesNotContain(PROMPT, UPSTREAM_KEY, CLIENT_KEY, "synthetic-private-response");
            });
            var fields = capture.list.getFirst().getKeyValuePairs().stream()
                    .collect(Collectors.toMap(kv -> kv.key, kv -> kv.value));
            assertThat(fields).containsAllEntriesOf(Map.of("callerId", CALLER, "endpoint", CHAT, "provider", "qwen",
                    "model", "model/revision", "status", 200, "promptTokens", 2L, "completionTokens", 3L,
                    "totalTokens", 5L));
            assertThat((Long) fields.get("latencyMs")).isNotNegative();
            assertThat(capture.list.getLast().getKeyValuePairs()).anySatisfy(kv -> {
                assertThat(kv.key).isEqualTo("status");
                assertThat(kv.value).isEqualTo(401);
            });
        } finally {
            logger.detachAppender(capture);
        }
    }

    private static MockMvc mvc(String upstream, String key, Duration timeout) {
        GatewayProperties properties = new GatewayProperties(Duration.ofSeconds(1), timeout,
                DataSize.ofKilobytes(1), DataSize.ofBytes(RESPONSE_LIMIT),
                new GatewayProperties.Provider(upstream + "/qwen/", upstream + "/qwen-rerank", key),
                new GatewayProperties.Provider(upstream + "/deepseek", null, key),
                new GatewayProperties.Provider(upstream + "/openai", null, key));
        return MockMvcBuilders.standaloneSetup(
                new ProxyController(new ProxyService(properties), FakeUpstream.JSON, properties,
                        new CallerRateLimits(RateLimitSettings.disabled(), null, Clock.systemUTC()),
                        MemoryResponseCache.disabled(),
                        new PromptRedactor(FakeUpstream.JSON, true, PromptRedactor.DEFAULT_TYPES), Optional.empty())).build();
    }

    private static ResultActions send(MockMvc mvc, String path, String body, String caller) throws Exception {
        var request = post(path).contentType(MediaType.APPLICATION_JSON).content(body)
                .header("Authorization", "Bearer " + CLIENT_KEY);
        if (caller != null) {
            request.header("X-Caller-Id", caller);
        }
        return mvc.perform(request);
    }

    private static ResultActions expectError(ResultActions result, int code, String errorCode) throws Exception {
        result.andExpect(status().is(code)).andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON));
        var body = result.andReturn().getResponse().getContentAsByteArray();
        var error = FakeUpstream.JSON.readTree(body).path("error");
        assertThat(error.path("code").asString()).isEqualTo(errorCode);
        assertThat(error.path("type").asString()).isNotBlank();
        assertThat(error.path("message").asString()).isNotBlank().doesNotContain(PROMPT, CLIENT_KEY, UPSTREAM_KEY);
        return result;
    }
}
