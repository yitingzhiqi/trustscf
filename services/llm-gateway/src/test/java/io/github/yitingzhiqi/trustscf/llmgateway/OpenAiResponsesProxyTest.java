package io.github.yitingzhiqi.trustscf.llmgateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.node.ObjectNode;

class OpenAiResponsesProxyTest {

    private static final String PREFIX = "trustscf.llm-gateway.";
    private static final String OPENAI = PREFIX + "openai.";
    private static final String CHAT = "/v1/chat/completions";
    private static final String REQUEST = """
            {"model":"openai/gpt-5.5","messages":[{"role":"user","content":"Fixture"}],"max_tokens":40}
            """;
    private static final String RESPONSE = """
            {"id":"resp_1","status":"completed","model":"gpt-5.5","created_at":1765300000,
             "output":[{"type":"message","content":[{"type":"output_text","text":"A"}]}],
             "usage":{"input_tokens":2,"output_tokens":3,"total_tokens":9}}
            """;
    private static final String ERROR = """
            { "error": {"message":"Synthetic upstream error","code":"fixture"} }
            """;
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-11T12:00:00Z"), ZoneOffset.UTC);

    @Test
    void defaultsToResponsesOnSpringBindingAndChargesReportedTotalTokens() {
        try (var upstream = new FakeUpstream(req -> new FakeUpstream.Reply(200, "text/plain", null, RESPONSE, 0))) {
            var counters = mock(CallerRateLimiter.class);
            when(counters.check(anyString(), anyString(), eq(100)))
                    .thenReturn(new CallerRateLimiter.Counters(1, 0));
            var limits = new CallerRateLimits(
                    new RateLimitSettings(true, "fixture", new RateLimitSettings.Limits(10, 100), null),
                    counters, CLOCK);
            gateway(upstream, upstream).run(context -> {
                assertThat(context.getBean(GatewayProperties.class).openai().chatApi()).isEqualTo("responses");
                send(mvc(context.getBean(ProxyService.class), context.getBean(GatewayProperties.class), limits), REQUEST)
                        .andExpect(status().isOk())
                        .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                        .andExpect(jsonPath("$.object").value("chat.completion"))
                        .andExpect(jsonPath("$.choices[0].message.content").value("A"))
                        .andExpect(jsonPath("$.usage.total_tokens").value(9))
                        .andExpect(header().string("X-Gateway-Served-Model", "openai/gpt-5.5"));
                assertThat(upstream.requests()).singleElement().satisfies(request -> {
                    assertThat(request.path()).isEqualTo("/openai/v1/responses");
                    assertThat(request.body()).isEqualTo(FakeUpstream.JSON.readTree("""
                            {"model":"gpt-5.5","input":[{"role":"user","content":"Fixture"}],
                             "max_output_tokens":40,"store":false}
                            """));
                });
                verify(counters).charge("fixture:rl:tok:t407:20261211", 9);
            });
        }
    }

    @Test
    void explicitChatCompletionsUsesExistingPathAndPassesThroughFields() {
        try (var upstream = new FakeUpstream(req -> FakeUpstream.Reply.json(200, "{}"))) {
            gateway(upstream, upstream).withPropertyValues(OPENAI + "chat-api=chat-completions").run(context -> {
                var request = ((ObjectNode) FakeUpstream.JSON.readTree(REQUEST)).put("logprobs", true);
                send(mvc(context.getBean(ProxyService.class), context.getBean(GatewayProperties.class)),
                        request.toString()).andExpect(status().isOk()).andExpect(content().string("{}"));
                assertThat(upstream.requests()).singleElement().satisfies(recorded -> {
                    assertThat(recorded.path()).isEqualTo("/openai/v1/chat/completions");
                    assertThat(recorded.body()).isEqualTo(request.put("model", "gpt-5.5"));
                });
            });
        }
    }

    @Test
    void rejectsInvalidChatApiAtStartup() {
        configuredGateway().withPropertyValues(OPENAI + "chat-api=invalid").run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).hasRootCauseInstanceOf(IllegalArgumentException.class)
                    .hasStackTraceContaining(OPENAI + "chat-api");
        });
    }

    @ParameterizedTest
    @MethodSource("unsupportedRequests")
    void rejectsUnsupportedParametersWithoutSendingAnAttempt(String field, String fields) {
        try (var upstream = new FakeUpstream(req -> FakeUpstream.Reply.json(200, RESPONSE))) {
            gateway(upstream, upstream).run(context -> {
                send(mvc(context.getBean(ProxyService.class), context.getBean(GatewayProperties.class)),
                        "{\"model\":\"openai/gpt-5.5\"," + fields + "}")
                        .andExpect(status().isBadRequest())
                        .andExpect(header().string("X-Gateway-Attempts", "0"))
                        .andExpect(jsonPath("$.error.type").value("invalid_request_error"))
                        .andExpect(jsonPath("$.error.code").value("unsupported_parameter"))
                        .andExpect(jsonPath("$.error.message").value(
                                "Parameter '" + field + "' is not supported for the OpenAI Responses API"));
                assertThat(upstream.requests()).isEmpty();
            });
        }
    }

    static Stream<Arguments> unsupportedRequests() {
        return Stream.of(
                Arguments.of("logprobs", "\"logprobs\":true,\"messages\":[]"),
                Arguments.of("n", "\"n\":2,\"messages\":[]"),
                Arguments.of("messages.role", """
                        "messages":[{"role":"function","content":"Fixture"}]
                        """),
                Arguments.of("messages.content.type", """
                        "messages":[{"role":"user","content":[{"type":"image_url","image_url":{"url":"fixture"}}]}]
                        """),
                Arguments.of("messages.content.type", """
                        "messages":[{"role":"assistant","content":[{"type":"audio"}]}]
                        """),
                Arguments.of("messages.content.type", """
                        "messages":[{"role":"tool","tool_call_id":"call_1","content":[{"type":"file"}]}]
                        """),
                Arguments.of("tools.type", "\"messages\":[],\"tools\":[{\"type\":\"web_search\"}]"));
    }

    @ParameterizedTest
    @ValueSource(ints = {400, 429, 500})
    void passesThroughNonSuccessStatusBodyAndRetryAfter(int code) {
        try (var openai = new FakeUpstream(req -> new FakeUpstream.Reply(code, "application/json", "7", ERROR, 0))) {
            gateway(openai, openai).run(context -> {
                var result = send(mvc(context.getBean(ProxyService.class), context.getBean(GatewayProperties.class)),
                        REQUEST).andExpect(status().is(code)).andExpect(content().string(ERROR));
                if (code == 429) {
                    result.andExpect(header().string("Retry-After", "7"));
                } else {
                    result.andExpect(header().doesNotExist("Retry-After"));
                }
                assertThat(openai.requests()).singleElement().satisfies(req ->
                        assertThat(req.path()).isEqualTo("/openai/v1/responses"));
            });
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {400, 429, 500})
    void failsOverFromOpenAiOnlyOnRetryableStatuses(int code) {
        try (var primary = new FakeUpstream(req -> FakeUpstream.Reply.json(code, ERROR));
                var backup = new FakeUpstream(req -> FakeUpstream.Reply.json(200, "{\"fixture\":true}"))) {
            gateway(primary, backup)
                    .withPropertyValues(PREFIX + "routes[0].model=openai/*",
                            PREFIX + "routes[0].fallbacks[0]=qwen/backup")
                    .run(context -> {
                        var result = send(mvc(context.getBean(ProxyService.class), context.getBean(GatewayProperties.class)),
                                REQUEST);
                        if (code == 400) {
                            result.andExpect(status().isBadRequest()).andExpect(content().string(ERROR))
                                    .andExpect(header().string("X-Gateway-Attempts", "1"));
                            assertThat(backup.requests()).isEmpty();
                        } else {
                            result.andExpect(status().isOk()).andExpect(jsonPath("$.fixture").value(true))
                                    .andExpect(header().string("X-Gateway-Attempts", "2"))
                                    .andExpect(header().string("X-Gateway-Served-Model", "qwen/backup"));
                            assertThat(backup.requests()).singleElement().satisfies(req ->
                                    assertThat(req.path()).isEqualTo("/qwen/v1/chat/completions"));
                        }
                    });
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"{", "{\"status\":\"failed\"}"})
    void returnsInvalidResponseWithoutFailover(String body) {
        try (var primary = new FakeUpstream(req -> FakeUpstream.Reply.json(200, body));
                var backup = new FakeUpstream(req -> FakeUpstream.Reply.json(200, "{}"))) {
            gateway(primary, backup)
                    .withPropertyValues(PREFIX + "routes[0].model=openai/*",
                            PREFIX + "routes[0].fallbacks[0]=qwen/backup")
                    .run(context -> {
                        send(mvc(context.getBean(ProxyService.class), context.getBean(GatewayProperties.class)), REQUEST)
                                .andExpect(status().isBadGateway())
                                .andExpect(jsonPath("$.error.code").value("upstream_invalid_response"))
                                .andExpect(header().string("X-Gateway-Attempts", "1"));
                        assertThat(primary.requests()).hasSize(1);
                        assertThat(backup.requests()).isEmpty();
                    });
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void appliesAdapterAfterRewritingQwenFallback(boolean supported) {
        try (var openai = new FakeUpstream(req -> FakeUpstream.Reply.json(200, RESPONSE));
                var qwen = new FakeUpstream(req -> FakeUpstream.Reply.json(500, ERROR))) {
            gateway(openai, qwen).withPropertyValues(PREFIX + "routes[0].model=qwen/*",
                    PREFIX + "routes[0].fallbacks[0]=openai/gpt-5.5",
                    PREFIX + "routes[0].fallbacks[1]=deepseek/backup").run(context -> {
                        var request = ((ObjectNode) FakeUpstream.JSON.readTree(REQUEST))
                                .put("model", "qwen/primary").put("enable_thinking", true);
                        if (!supported) {
                            request.put("logprobs", true);
                        }
                        var result = send(mvc(context.getBean(ProxyService.class), context.getBean(GatewayProperties.class)),
                                request.toString());
                        assertThat(qwen.requests()).singleElement().satisfies(req ->
                                assertThat(req.path()).isEqualTo("/qwen/v1/chat/completions"));
                        if (supported) {
                            result.andExpect(status().isOk()).andExpect(header().string("X-Gateway-Attempts", "2"))
                                    .andExpect(header().string("X-Gateway-Served-Model", "openai/gpt-5.5"));
                            assertThat(openai.requests()).singleElement().satisfies(req -> {
                                assertThat(req.path()).isEqualTo("/openai/v1/responses");
                                assertThat(req.body().path("max_output_tokens").intValue()).isEqualTo(40);
                                assertThat(req.body().has("enable_thinking")).isFalse();
                            });
                        } else {
                            result.andExpect(status().isBadRequest()).andExpect(header().string("X-Gateway-Attempts", "1"))
                                    .andExpect(jsonPath("$.error.code").value("unsupported_parameter"));
                            assertThat(openai.requests()).isEmpty();
                        }
                    });
        }
    }

    private static ApplicationContextRunner configuredGateway() {
        return new ApplicationContextRunner()
                .withInitializer(context -> context.getEnvironment().getPropertySources()
                        .remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME))
                .withInitializer(new ConfigDataApplicationContextInitializer())
                .withUserConfiguration(GatewayConfiguration.class);
    }

    private static ApplicationContextRunner gateway(FakeUpstream openai, FakeUpstream qwen) {
        return configuredGateway().withPropertyValues(
                OPENAI + "base-url=" + openai.url("/openai/v1"), OPENAI + "api-key=synthetic-openai",
                PREFIX + "qwen.base-url=" + qwen.url("/qwen/v1"), PREFIX + "qwen.api-key=synthetic-qwen",
                PREFIX + "deepseek.base-url=" + qwen.url("/deepseek/v1"), PREFIX + "deepseek.api-key=synthetic-deepseek");
    }

    private static MockMvc mvc(ProxyService proxy, GatewayProperties properties) {
        return mvc(proxy, properties, new CallerRateLimits(RateLimitSettings.disabled(), null, CLOCK));
    }

    private static MockMvc mvc(ProxyService proxy, GatewayProperties properties, CallerRateLimits limits) {
        return MockMvcBuilders.standaloneSetup(
                new ProxyController(proxy, FakeUpstream.JSON, properties, limits, MemoryResponseCache.disabled(),
                        new PromptRedactor(FakeUpstream.JSON, true, PromptRedactor.DEFAULT_TYPES), Optional.empty()))
                .build();
    }

    private static ResultActions send(MockMvc mvc, String body) throws Exception {
        return mvc.perform(post(CHAT).contentType(MediaType.APPLICATION_JSON)
                .header("X-Caller-Id", "t407").content(body));
    }

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(GatewayProperties.class)
    @Import(ProxyService.class)
    static class GatewayConfiguration {
    }
}
