package io.github.yitingzhiqi.trustscf.llmgateway;

import static io.github.yitingzhiqi.trustscf.llmgateway.FakeUpstream.JSON;
import static io.github.yitingzhiqi.trustscf.llmgateway.PromptRedactorTest.BANK_CARD;
import static io.github.yitingzhiqi.trustscf.llmgateway.PromptRedactorTest.CREDIT_CODE;
import static io.github.yitingzhiqi.trustscf.llmgateway.PromptRedactorTest.EMAIL;
import static io.github.yitingzhiqi.trustscf.llmgateway.PromptRedactorTest.ID_CARD;
import static io.github.yitingzhiqi.trustscf.llmgateway.PromptRedactorTest.PHONE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.util.unit.DataSize;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

class ProxyRedactionTest {
    private static final String CHAT = "/v1/chat/completions";
    private static final String HEADER = "X-Gateway-Redactions";
    private static final String CACHE_HEADER = "X-Gateway-Cache";
    private static final String CALLER = "fixture";
    private static final String PREFIX = "redaction-test";
    private static final String ALL_TYPES_SEGMENT = "chat-r17fcc4f9";
    private static final String PHONE_SEGMENT = "chat-r97d9f1fe";
    private static final String ALL = String.join(" ", PHONE, ID_CARD, CREDIT_CODE, BANK_CARD, EMAIL);
    private static final String MASKED = "[PHONE_1] [ID_CARD_1] [CREDIT_CODE_1] [BANK_CARD_1] [EMAIL_1]";
    private static final String CHAT_REPLY = """
            {"choices":[{"message":{"content":"%s"}}],"usage":{"total_tokens":17}}
            """.formatted(MASKED);
    private static final Clock CLOCK = Clock.systemUTC();

    private final MemoryResponseCache memory = new MemoryResponseCache(CLOCK);

    @Test
    void forwardsRedactedRequestAndRestoresMissAndHitWhileStoringOnlyPlaceholders() throws Exception {
        ObjectNode request = chat("qwen/test", ALL).put("temperature", 0);
        var logger = (Logger) LoggerFactory.getLogger(ProxyController.class);
        var capture = new ListAppender<ILoggingEvent>();
        capture.start();
        logger.addAppender(capture);
        try (var gateway = gateway(PromptRedactor.DEFAULT_TYPES, incoming -> reply(200, CHAT_REPLY))) {
            var first = gateway.send(CHAT, request);
            assertThat(first.getStatus()).isEqualTo(200);
            assertThat(first.getHeader(HEADER)).isEqualTo("5");
            assertThat(first.getHeader(CACHE_HEADER)).isEqualTo("miss");
            assertThat(message(responseJson(first)).path("content").stringValue()).isEqualTo(ALL);
            assertThat(responseJson(first).at("/usage/total_tokens").intValue()).isEqualTo(17);

            var hit = gateway.send(CHAT, request);
            assertThat(hit.getHeader(CACHE_HEADER)).isEqualTo("hit");
            assertThat(hit.getHeader(HEADER)).isEqualTo("5");
            assertThat(hit.getContentAsByteArray()).isEqualTo(first.getContentAsByteArray());

            assertThat(gateway.primary.requests()).singleElement().satisfies(incoming -> {
                assertThat(incoming.body().at("/messages/0/content").stringValue()).isEqualTo(MASKED);
                assertThat(incoming.body().toString()).doesNotContain(PHONE, ID_CARD, CREDIT_CODE, BANK_CARD, EMAIL);
            });

            var entry = memory.lookup(expectedKey(request, ALL_TYPES_SEGMENT));
            assertThat(entry).isNotNull();
            assertThat(new String(entry.body(), StandardCharsets.UTF_8)).isEqualTo(CHAT_REPLY)
                    .doesNotContain(PHONE, ID_CARD, CREDIT_CODE, BANK_CARD, EMAIL);

            assertThat(capture.list).hasSize(2).allSatisfy(event -> {
                var fields = event.getKeyValuePairs();
                assertThat(fields).extracting(pair -> pair.key).containsSubsequence("cache", "redactions");
                assertThat(fields).anySatisfy(pair -> {
                    assertThat(pair.key).isEqualTo("redactions");
                    assertThat(pair.value).isEqualTo(Map.of(
                            "PHONE", 1, "ID_CARD", 1, "CREDIT_CODE", 1, "BANK_CARD", 1, "EMAIL", 1));
                });
                assertThat(event.getFormattedMessage() + fields + event.getThrowableProxy())
                        .doesNotContain(PHONE, ID_CARD, CREDIT_CODE, BANK_CARD, EMAIL,
                                "[PHONE_1]", "[ID_CARD_1]", "[CREDIT_CODE_1]", "[BANK_CARD_1]", "[EMAIL_1]");
            });
        } finally {
            logger.detachAppender(capture);
            capture.stop();
        }
    }

    @Test
    void isolatesCacheByTypeSetAndKeepsDisabledChatKey() throws Exception {
        ObjectNode request = chat("qwen/test", PHONE + " " + EMAIL).put("temperature", 0);
        String legacyKey = expectedKey(request, "chat");
        try (var gateway = new Gateway(false, PromptRedactor.DEFAULT_TYPES,
                incoming -> reply(200, "{\"choices\":[{\"message\":{\"content\":\"" + PHONE + "\"}}]}"), null,
                unlimited())) {
            var response = gateway.send(CHAT, request);
            assertThat(response.getHeader(CACHE_HEADER)).isEqualTo("miss");
            assertThat(response.getHeader(HEADER)).isNull();
            assertThat(gateway.primary.requests().getFirst().body().at("/messages/0/content").stringValue())
                    .isEqualTo(PHONE + " " + EMAIL);
            assertThat(memory.lookup(legacyKey)).isNotNull();
        }

        try (var gateway = gateway(PromptRedactor.DEFAULT_TYPES, incoming -> reply(200, CHAT_REPLY))) {
            assertThat(gateway.send(CHAT, request).getHeader(CACHE_HEADER)).isEqualTo("miss");
            assertThat(memory.lookup(expectedKey(request, ALL_TYPES_SEGMENT))).isNotNull();
        }
        try (var gateway = gateway("PHONE", incoming -> reply(200, CHAT_REPLY))) {
            var first = gateway.send(CHAT, request);
            assertThat(first.getHeader(CACHE_HEADER)).isEqualTo("miss");
            assertThat(first.getHeader(HEADER)).isEqualTo("1");
            assertThat(gateway.primary.requests().getFirst().body().at("/messages/0/content").stringValue())
                    .isEqualTo("[PHONE_1] " + EMAIL);
            assertThat(memory.lookup(expectedKey(request, PHONE_SEGMENT))).isNotNull();
            assertThat(gateway.send(CHAT, request).getHeader(CACHE_HEADER)).isEqualTo("hit");
        }
        try (var gateway = gateway("EMAIL,PHONE,BANK_CARD,ID_CARD,CREDIT_CODE", incoming -> reply(200, CHAT_REPLY))) {
            assertThat(gateway.send(CHAT, request).getHeader(CACHE_HEADER)).isEqualTo("hit");
            assertThat(gateway.primary.requests()).isEmpty();
        }
    }

    @Test
    void handlesTextPartsToolArgumentsAndReasoningWithoutChangingOtherFields() throws Exception {
        ObjectNode request = (ObjectNode) JSON.readTree("""
                {"model":"qwen/test","messages":[{"role":"assistant","name":"%1$s",
                 "content":[{"type":"text","text":"%1$s"},{"type":"image_url","text":"%1$s"},{"text":"%1$s"}],
                 "tool_call_id":"%1$s","reasoning_content":"%1$s",
                 "tool_calls":[{"function":{"name":"%1$s","arguments":"{\\"email\\":\\"%2$s\\"}"}}]}],
                 "tools":[{"function":{"description":"%1$s"}}]}
                """.formatted(PHONE, EMAIL));
        String upstreamReply = """
                {"choices":[{"message":{"name":"[PHONE_1]","reasoning_content":"[PHONE_1]",
                 "content":[{"type":"text","text":"[PHONE_1]"},{"type":"image_url","text":"[PHONE_1]"}],
                 "tool_calls":[{"function":{"arguments":"{\\"email\\":\\"[EMAIL_1]\\"}"}}]}}]}
                """;
        try (var gateway = gateway(PromptRedactor.DEFAULT_TYPES, incoming -> reply(200, upstreamReply))) {
            var response = gateway.send(CHAT, request);
            assertThat(response.getHeader(HEADER)).isEqualTo("2");
            var outbound = gateway.primary.requests().getFirst().body();
            assertThat(outbound.at("/messages/0/content/0/text").stringValue()).isEqualTo("[PHONE_1]");
            assertThat(outbound.at("/messages/0/content/1/text").stringValue()).isEqualTo(PHONE);
            assertThat(outbound.at("/messages/0/content/2/text").stringValue()).isEqualTo(PHONE);
            assertThat(outbound.at("/messages/0/tool_calls/0/function/arguments").stringValue())
                    .isEqualTo("{\"email\":\"[EMAIL_1]\"}");
            for (String field : List.of("name", "tool_call_id")) {
                assertThat(outbound.at("/messages/0/" + field).stringValue()).isEqualTo(PHONE);
            }
            assertThat(outbound.at("/messages/0/tool_calls/0/function/name").stringValue()).isEqualTo(PHONE);
            assertThat(outbound.at("/messages/0/reasoning_content").stringValue()).isEqualTo("[PHONE_1]");
            assertThat(outbound.at("/tools/0/function/description").stringValue()).isEqualTo("[PHONE_1]");
            var message = message(responseJson(response));
            assertThat(message.path("name").stringValue()).isEqualTo("[PHONE_1]");
            assertThat(message.path("reasoning_content").stringValue()).isEqualTo(PHONE);
            assertThat(message.at("/content/0/text").stringValue()).isEqualTo(PHONE);
            assertThat(message.at("/content/1/text").stringValue()).isEqualTo("[PHONE_1]");
            assertThat(JSON.readTree(message.at("/tool_calls/0/function/arguments").stringValue()).path("email")
                    .stringValue()).isEqualTo(EMAIL);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"qwen/test", "openai/fixture"})
    void agentToolLoopKeepsIdentifiersInsideAndHandsOriginalsToTheCaller(String model) throws Exception {
        // Second round of an agent: the caller sends back a tool call and the tool's JSON result.
        ObjectNode request = chat(model, "Check supplier " + CREDIT_CODE);
        var messages = (ArrayNode) request.path("messages");
        messages.addObject().put("role", "assistant").putArray("tool_calls").addObject()
                .put("id", "call_1").put("type", "function").putObject("function").put("name", "findSupplier")
                .put("arguments", "{\"creditCode\":\"" + CREDIT_CODE + "\",\"phone\":" + PHONE + "}");
        messages.addObject().put("role", "tool").put("tool_call_id", "call_1")
                .put("content", "{\"contact\":\"line\\n" + PHONE + "\",\"card\":\"4000 0000 0000 0002\"}");
        String arguments = """
                {"card":"[BANK_CARD_1]","creditCode":"[CREDIT_CODE_1]"}""".replace("\"", "\\\"");
        String upstreamReply = model.startsWith("openai/") ? """
                {"id":"resp_fixture","status":"completed","model":"fixture","output":[{"type":"function_call",
                 "call_id":"call_2","name":"pay","arguments":"%s"}]}
                """.formatted(arguments) : """
                {"choices":[{"message":{"content":null,"tool_calls":[{"id":"call_2","type":"function",
                 "function":{"name":"pay","arguments":"%s"}}]}}]}
                """.formatted(arguments);
        try (var gateway = gateway(PromptRedactor.DEFAULT_TYPES, incoming -> reply(200, upstreamReply))) {
            var response = gateway.send(CHAT, request);
            assertThat(response.getStatus()).isEqualTo(200);
            assertThat(response.getHeader(HEADER)).isEqualTo("3");
            var outbound = gateway.primary.requests().getFirst().body();
            assertThat(outbound.toString()).doesNotContain(CREDIT_CODE, PHONE, "4000 0000");
            var sent = model.startsWith("openai/") ? outbound.at("/input/1/arguments")
                    : outbound.at("/messages/1/tool_calls/0/function/arguments");
            assertThat(JSON.readTree(sent.stringValue())).isEqualTo(JSON.readTree(
                    "{\"creditCode\":\"[CREDIT_CODE_1]\",\"phone\":\"[PHONE_1]\"}"));
            var call = message(responseJson(response)).at("/tool_calls/0/function/arguments").stringValue();
            assertThat(JSON.readTree(call)).isEqualTo(JSON.readTree(
                    "{\"card\":\"4000 0000 0000 0002\",\"creditCode\":\"" + CREDIT_CODE + "\"}"));
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {400, 500})
    void upstreamErrorsKeepOriginalBytes(int status) throws Exception {
        try (var gateway = gateway(PromptRedactor.DEFAULT_TYPES, incoming -> reply(status, CHAT_REPLY))) {
            var response = gateway.send(CHAT, chat("qwen/test", ALL));
            assertThat(response.getStatus()).isEqualTo(status);
            assertThat(response.getContentAsString()).isEqualTo(CHAT_REPLY);
            assertThat(response.getHeader(HEADER)).isEqualTo("5");
        }
    }

    @Test
    void malformedSuccessBodyIsPassedThroughWithSafeWarningAndZeroCountIsReported() throws Exception {
        String body = "{}\n[PHONE_1]";
        var logger = (Logger) LoggerFactory.getLogger(PromptRedactor.class);
        var capture = new ListAppender<ILoggingEvent>();
        capture.start();
        logger.addAppender(capture);
        try (var gateway = gateway(PromptRedactor.DEFAULT_TYPES, incoming -> reply(200, body))) {
            var response = gateway.send(CHAT, chat("qwen/test", "Synthetic prompt"));
            assertThat(response.getStatus()).isEqualTo(200);
            assertThat(response.getHeader(HEADER)).isEqualTo("0");
            assertThat(response.getContentAsString()).isEqualTo(body);
            assertThat(capture.list).singleElement().satisfies(event -> {
                assertThat(event.getKeyValuePairs().toString()).contains("redaction_restore_failed");
                assertThat(event.getFormattedMessage() + event.getKeyValuePairs()).doesNotContain("[PHONE_1]");
                assertThat(event.getThrowableProxy()).isNull();
            });
        } finally {
            logger.detachAppender(capture);
            capture.stop();
        }
    }

    @Test
    void fallbackAlsoReceivesRedactedRequest() throws Exception {
        try (var gateway = new Gateway(true, PromptRedactor.DEFAULT_TYPES, incoming -> reply(500, "{}"),
                incoming -> reply(200, CHAT_REPLY), unlimited())) {
            var response = gateway.send(CHAT, chat("qwen/test", ALL));
            assertThat(response.getHeader("X-Gateway-Attempts")).isEqualTo("2");
            assertThat(response.getHeader("X-Gateway-Served-Model")).isEqualTo("deepseek/backup");
            assertThat(message(responseJson(response)).path("content").stringValue()).isEqualTo(ALL);
            for (FakeUpstream upstream : List.of(gateway.primary, gateway.backup)) {
                assertThat(upstream.requests()).singleElement().satisfies(incoming ->
                        assertThat(incoming.body().at("/messages/0/content").stringValue()).isEqualTo(MASKED));
            }
        }
    }

    @Test
    void restoresChatAfterTheOpenAiResponsesAdapter() throws Exception {
        String upstreamReply = """
                {"id":"resp_fixture","status":"completed","model":"fixture",
                 "output":[{"type":"message","content":[{"type":"output_text","text":"%s"}]}]}
                """.formatted(MASKED);
        try (var gateway = gateway(PromptRedactor.DEFAULT_TYPES, incoming -> reply(200, upstreamReply))) {
            var response = gateway.send(CHAT, chat("openai/fixture", ALL));
            assertThat(response.getStatus()).isEqualTo(200);
            assertThat(response.getHeader(HEADER)).isEqualTo("5");
            assertThat(message(responseJson(response)).path("content").stringValue()).isEqualTo(ALL);
            assertThat(gateway.primary.requests()).singleElement().satisfies(incoming -> {
                assertThat(incoming.path()).isEqualTo("/v1/responses");
                assertThat(incoming.body().at("/input/0/content").stringValue()).isEqualTo(MASKED);
                assertThat(incoming.body().toString()).doesNotContain(PHONE, ID_CARD, CREDIT_CODE, BANK_CARD, EMAIL);
            });
        }
    }

    @Test
    void gatewayAddsCountOnUpstreamFailureButOmitsItOnAdapterRejection() throws Exception {
        try (var gateway = gateway(PromptRedactor.DEFAULT_TYPES, incoming -> reply(200, "{"))) {
            ObjectNode request = chat("openai/fixture", ALL);
            var invalid = gateway.send(CHAT, request.deepCopy().put("logprobs", true));
            assertThat(invalid.getStatus()).isEqualTo(400);
            assertThat(invalid.getHeader(HEADER)).isNull();
            assertThat(gateway.primary.requests()).isEmpty();
            var failure = gateway.send(CHAT, request);
            assertThat(failure.getStatus()).isEqualTo(502);
            assertThat(failure.getHeader(HEADER)).isEqualTo("5");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"/v1/embeddings", "/v1/reranks"})
    void leavesNonChatRequestsUntouched(String endpoint) throws Exception {
        ObjectNode request = chat("qwen/test", ALL).put("input", ALL);
        try (var gateway = gateway(PromptRedactor.DEFAULT_TYPES, incoming -> reply(200, CHAT_REPLY))) {
            var response = gateway.send(endpoint, request);
            assertThat(response.getHeader(HEADER)).isNull();
            assertThat(response.getContentAsString()).isEqualTo(CHAT_REPLY);
            assertThat(gateway.primary.requests()).singleElement().satisfies(incoming ->
                    assertThat(incoming.body()).isEqualTo(request.deepCopy().put("model", "test")));
        }
    }

    @Test
    void gatewayRejectionsOmitTheHeader() throws Exception {
        var limiter = mock(CallerRateLimiter.class);
        when(limiter.check(anyString(), anyString(), anyInt())).thenReturn(new CallerRateLimiter.Counters(3, 0));
        var settings = new RateLimitSettings(true, PREFIX, new RateLimitSettings.Limits(2, 100), Map.of());
        try (var gateway = new Gateway(true, PromptRedactor.DEFAULT_TYPES, incoming -> reply(200, CHAT_REPLY),
                null, new CallerRateLimits(settings, limiter, CLOCK))) {
            var invalid = gateway.send(CHAT, chat("qwen/test", ALL).put("stream", true));
            assertThat(invalid.getStatus()).isEqualTo(400);
            assertThat(invalid.getHeader(HEADER)).isNull();
            var rateLimited = gateway.send(CHAT, chat("qwen/test", ALL));
            assertThat(rateLimited.getStatus()).isEqualTo(429);
            assertThat(rateLimited.getHeader(HEADER)).isNull();
            assertThat(gateway.primary.requests()).isEmpty();
        }
    }

    @Test
    void bindsEnvStyleSettingsFromApplicationYamlAndRejectsUnknownTypeAtStartup() {
        var contextRunner = new ApplicationContextRunner()
                .withInitializer(new ConfigDataApplicationContextInitializer())
                .withBean(JsonMapper.class, () -> JSON)
                .withUserConfiguration(PromptRedactor.class);
        contextRunner.withPropertyValues("TRUSTSCF_LLM_GATEWAY_REDACTION_TYPES=PHONE").run(context -> {
            assertThat(context).hasNotFailed();
            var result = context.getBean(PromptRedactor.class).redact(ChatRoutes.CHAT, chat("qwen/test", ALL));
            assertThat(result.counts()).isEqualTo(Map.of("PHONE", 1));
            assertThat(result.cacheSegment()).isEqualTo(PHONE_SEGMENT);
        });
        contextRunner.withPropertyValues("TRUSTSCF_LLM_GATEWAY_REDACTION_TYPES=PHONE,UNKNOWN").run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).hasRootCauseInstanceOf(IllegalArgumentException.class)
                    .hasStackTraceContaining("Unknown trustscf.llm-gateway.redaction.types value: UNKNOWN");
        });
        contextRunner.withPropertyValues("TRUSTSCF_LLM_GATEWAY_REDACTION_ENABLED=false").run(context -> {
            assertThat(context).hasNotFailed();
            var result = context.getBean(PromptRedactor.class).redact(ChatRoutes.CHAT, chat("qwen/test", ALL));
            assertThat(result.counts()).isEmpty();
            assertThat(result.cacheSegment()).isNull();
        });
    }

    private Gateway gateway(String types, Function<FakeUpstream.Request, FakeUpstream.Reply> script) {
        return new Gateway(true, types, script, null, unlimited());
    }

    private static CallerRateLimits unlimited() {
        return new CallerRateLimits(RateLimitSettings.disabled(), null, CLOCK);
    }

    private static String expectedKey(ObjectNode request, String segment) {
        String legacy = CacheKeys.key(PREFIX, ChatRoutes.CHAT, CALLER, request);
        return legacy.replace(":cache:chat:", ":cache:" + segment + ":");
    }

    private static ObjectNode chat(String model, String text) {
        ObjectNode body = JSON.createObjectNode().put("model", model);
        body.putArray("messages").addObject().put("role", "user").put("content", text);
        return body;
    }

    private static FakeUpstream.Reply reply(int status, String body) {
        return FakeUpstream.Reply.json(status, body);
    }

    private static JsonNode responseJson(MockHttpServletResponse response) {
        return JSON.readTree(response.getContentAsByteArray());
    }

    private static JsonNode message(JsonNode response) {
        return response.at("/choices/0/message");
    }

    private final class Gateway implements AutoCloseable {
        private final FakeUpstream primary;
        private final FakeUpstream backup;
        private final ProxyService service;
        private final MockMvc mvc;

        Gateway(boolean enabled, String types, Function<FakeUpstream.Request, FakeUpstream.Reply> primaryScript,
                Function<FakeUpstream.Request, FakeUpstream.Reply> backupScript, CallerRateLimits limits) {
            primary = new FakeUpstream(primaryScript);
            backup = backupScript == null ? null : new FakeUpstream(backupScript);
            var routes = backup == null ? List.<GatewayProperties.Route>of()
                    : List.of(new GatewayProperties.Route(List.of(), "qwen/*", null, List.of("deepseek/backup")));
            var provider = new GatewayProperties.Provider(primary.url("/v1"), primary.url("/v1"), "synthetic-redaction");
            var properties = new GatewayProperties(Duration.ofSeconds(1), Duration.ofSeconds(2),
                    DataSize.ofKilobytes(4), DataSize.ofKilobytes(4), provider,
                    backup == null ? null : new GatewayProperties.Provider(backup.url("/v1"), null, "synthetic-backup"),
                    new GatewayProperties.Provider(primary.url("/v1"), null, "synthetic-openai", "responses"),
                    true, routes, new GatewayProperties.CircuitBreakerSettings(20, 10, 50,
                            Duration.ofSeconds(30), 3));
            var settings = new CacheSettings(true, PREFIX, Duration.ofHours(24), Duration.ofDays(7), DataSize.ofKilobytes(4));
            service = new ProxyService(properties);
            mvc = MockMvcBuilders.standaloneSetup(new ProxyController(service, JSON, properties, limits,
                    new ResponseCaches(settings, memory, CLOCK), new PromptRedactor(JSON, enabled, types), Optional.empty())).build();
        }

        MockHttpServletResponse send(String endpoint, ObjectNode body) throws Exception {
            return mvc.perform(post(endpoint).contentType(MediaType.APPLICATION_JSON)
                    .header("X-Caller-Id", CALLER).content(body.toString())).andReturn().getResponse();
        }

        @Override
        public void close() {
            service.closeTransport();
            primary.close();
            if (backup != null) {
                backup.close();
            }
        }
    }
}
