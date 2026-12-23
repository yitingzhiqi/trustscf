package io.github.yitingzhiqi.trustscf.llmgateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.tracing.test.simple.SimpleSpan;
import io.micrometer.tracing.test.simple.SimpleTracer;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.util.unit.DataSize;
import tools.jackson.databind.node.ObjectNode;

class ProxyRoutingTest {

    private static final String CHAT = "/v1/chat/completions";
    private static final String SERVED = "X-Gateway-Served-Model";
    private static final String ATTEMPTS = "X-Gateway-Attempts";
    private static final String KEY = "synthetic-routing-token";
    private static final String PROMPT = "synthetic-request-marker";
    private static final String REQUEST = """
            {"model":"QwEn/a","messages":[{"role":"user","content":"%s"}],
             "tools":[{"type":"function","function":{"name":"lookup"}}],"tool_choice":"auto",
             "temperature":0.2,"top_p":0.9,"seed":7,"enable_thinking":true,"thinking":{"type":"enabled"},
             "reasoning_effort":"low","max_tokens":16}
            """.formatted(PROMPT);
    private static final GatewayProperties.CircuitBreakerSettings DEFAULT_BREAKER =
            new GatewayProperties.CircuitBreakerSettings(20, 10, 50, Duration.ofSeconds(30), 3);
    private static final GatewayProperties.CircuitBreakerSettings QUICK_BREAKER =
            new GatewayProperties.CircuitBreakerSettings(4, 2, 50, Duration.ofSeconds(1), 2);

    @Test
    void matchesFirstRuleByExactCallerAndModelThenProviderWildcardAndGlobalWildcard() throws Exception {
        try (var upstream = new FakeUpstream(req -> FakeUpstream.Reply.json(200, "{}"))) {
            var all = provider(upstream, "");
            var mvc = mvc(all, all, all, true, DEFAULT_BREAKER,
                    new GatewayProperties.Route(List.of("risk-agent"), "QWEN/a", "qwen/exact", null),
                    new GatewayProperties.Route(List.of("risk-agent"), "qwen/*", "qwen/provider", null),
                    rule("*", "qwen/global"));
            send(mvc, CHAT, REQUEST, "risk-agent").andExpect(header().string(SERVED, "qwen/exact"));
            send(mvc, CHAT, body("qwen/A").toString(), "risk-agent")
                    .andExpect(header().string(SERVED, "qwen/provider"));
            send(mvc, CHAT, REQUEST, "Risk-agent").andExpect(header().string(SERVED, "qwen/global"));
            send(mvc, CHAT, body("openai/a").toString(), "risk-agent")
                    .andExpect(header().string(SERVED, "qwen/global"));
            assertThat(upstream.requests()).extracting(req -> req.body().path("model").asString())
                    .containsExactly("exact", "provider", "global", "global");
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void unmatchedOrDisabledRulesForwardOnlyRequestedModel(boolean enabled) throws Exception {
        try (var upstream = new FakeUpstream(req -> FakeUpstream.Reply.json(500, "{}"))) {
            var all = provider(upstream, "");
            var mvc = mvc(all, all, all, enabled, DEFAULT_BREAKER,
                    rule(enabled ? "qwen/A" : "qwen/*", "qwen/changed", "deepseek/backup"));
            send(mvc, CHAT, REQUEST, "risk-agent").andExpect(status().isInternalServerError())
                    .andExpect(header().string(SERVED, "qwen/a")).andExpect(header().string(ATTEMPTS, "1"));
            assertThat(upstream.requests()).singleElement()
                    .satisfies(req -> assertThat(req.body()).isEqualTo(body("a")));
        }
    }

    @ParameterizedTest
    @CsvSource({"200,200,1", "429,200,2", "500,200,2", "503,200,2", "400,400,1",
            "401,401,1", "403,403,1", "404,404,1", "413,413,1", "422,422,1"})
    void fallsBackOnlyForEligibleHttpStatuses(int upstreamStatus, int resultStatus, int attempts) throws Exception {
        try (var qwen = new FakeUpstream(req -> FakeUpstream.Reply.json(upstreamStatus, "{\"primary\":true}"));
                var backup = new FakeUpstream(req -> FakeUpstream.Reply.json(200, "{\"backup\":true}"))) {
            var mvc = mvc(provider(qwen, ""), provider(backup, ""), provider(backup, ""), true, DEFAULT_BREAKER,
                    rule("qwen/*", null, "deepseek/backup"));
            send(mvc, CHAT, REQUEST, "risk-agent").andExpect(status().is(resultStatus))
                    .andExpect(header().string(ATTEMPTS, Integer.toString(attempts)))
                    .andExpect(header().string(SERVED, attempts == 1 ? "qwen/a" : "deepseek/backup"))
                    .andExpect(content().string(attempts == 1 ? "{\"primary\":true}" : "{\"backup\":true}"));
            assertThat(qwen.requests()).hasSize(1);
            assertThat(backup.requests()).hasSize(attempts - 1);
        }
    }

    /** An unpaid account answers 4xx, but is an outage like any other (ADR-0047). */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "400|{\"error\":{\"code\":\"Arrearage\",\"message\":\"x\"}}|2", "403|{\"code\":\"Arrearage\"}|2",
        "400|{\"error\":{\"code\":\"invalid_parameter\"}}|1", "400|Arrearage|1"})
    void anUnpaidAccountFallsBackAndOpensTheCircuit(int upstreamStatus, String answer, int attempts) throws Exception {
        try (var qwen = new FakeUpstream(req -> FakeUpstream.Reply.json(upstreamStatus, answer));
                var backup = new FakeUpstream(req -> FakeUpstream.Reply.json(200, "{}"))) {
            var mvc = mvc(provider(qwen, ""), provider(backup, ""), provider(backup, ""), true, QUICK_BREAKER,
                    rule("qwen/*", null, "deepseek/backup"));
            for (int i = 0; i < 3; i++) {
                send(mvc, CHAT, REQUEST, "risk-agent")
                        .andExpect(status().is(attempts == 2 ? 200 : upstreamStatus));
            }
            // After two failures the breaker is open and the third request does not reach the vendor.
            assertThat(qwen.requests()).hasSize(attempts == 2 ? 2 : 3);
            assertThat(backup.requests()).hasSize(attempts == 2 ? 3 : 0);
        }
    }

    @ParameterizedTest
    @CsvSource({"io,2", "timeout,2", "missing-key,1", "oversized,1"})
    void handlesTransportFailuresMissingKeyAndResponseLimit(String failure, int attempts) throws Exception {
        try (var primary = new FakeUpstream(req -> failure.equals("timeout")
                    ? new FakeUpstream.Reply(200, "application/json", null, "{}", 2500)
                    : FakeUpstream.Reply.json(200, " ".repeat(1025)));
                var backup = new FakeUpstream(req -> FakeUpstream.Reply.json(200, "{}"))) {
            var qwen = switch (failure) {
                case "io" -> new GatewayProperties.Provider(closedAddress(), null, KEY);
                case "missing-key" -> new GatewayProperties.Provider(primary.url(""), null, "");
                default -> provider(primary, "");
            };
            var fallback = provider(backup, "");
            var mvc = mvc(qwen, fallback, fallback, true, DEFAULT_BREAKER, rule("*", null, "deepseek/backup"));
            var result = send(mvc, CHAT, REQUEST, "risk-agent")
                    .andExpect(header().string(ATTEMPTS, Integer.toString(attempts)));
            if (failure.equals("oversized")) {
                result.andExpect(status().isBadGateway()).andExpect(header().string(SERVED, "qwen/a"));
                assertError(result, "upstream_body_too_large");
                assertThat(backup.requests()).isEmpty();
            } else {
                result.andExpect(status().isOk()).andExpect(header().string(SERVED, "deepseek/backup"));
                assertThat(backup.requests()).hasSize(1);
            }
            assertThat(primary.requests()).hasSize(failure.equals("timeout") || failure.equals("oversized") ? 1 : 0);
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {429, 503})
    void preservesLastRealResponseWhenTrailingTargetIsSkipped(int lastStatus) throws Exception {
        try (var qwen = new FakeUpstream(req -> FakeUpstream.Reply.json(500, "first"));
                var backup = new FakeUpstream(req -> new FakeUpstream.Reply(lastStatus, "text/plain", "7", "last", 0))) {
            var mvc = mvc(provider(qwen, ""), provider(backup, ""),
                    new GatewayProperties.Provider(backup.url(""), null, ""), true, DEFAULT_BREAKER,
                    rule("*", null, "deepseek/b", "openai/c"));
            var result = send(mvc, CHAT, REQUEST, "risk-agent").andExpect(status().is(lastStatus))
                    .andExpect(header().string(SERVED, "deepseek/b")).andExpect(header().string(ATTEMPTS, "2"))
                    .andExpect(header().string("Content-Type", "text/plain")).andExpect(content().string("last"));
            if (lastStatus == 429) {
                result.andExpect(header().string("Retry-After", "7"));
            } else {
                result.andExpect(header().doesNotExist("Retry-After"));
            }
        }
    }

    @Test
    void returnsLastRealGatewayErrorWhenTrailingTargetIsSkipped() throws Exception {
        var qwen = new GatewayProperties.Provider(closedAddress(), null, KEY);
        var missing = new GatewayProperties.Provider("http://127.0.0.1:1", null, "");
        var mvc = mvc(qwen, missing, missing, true, DEFAULT_BREAKER, rule("*", null, "deepseek/b"));
        var result = send(mvc, CHAT, REQUEST, "risk-agent").andExpect(status().isBadGateway())
                .andExpect(header().string(SERVED, "qwen/a")).andExpect(header().string(ATTEMPTS, "1"));
        assertError(result, "upstream_io");
    }

    @Test
    void skipsOpenCircuitsAndKeepsLastMissingKeyOrLastOpenTargetForZeroAttempts() throws Exception {
        var settings = new GatewayProperties.CircuitBreakerSettings(4, 2, 50, Duration.ofSeconds(30), 2);
        try (var qwen = new FakeUpstream(req -> FakeUpstream.Reply.json(500, "{}"));
                var backup = new FakeUpstream(req -> FakeUpstream.Reply.json(
                        req.body().path("model").asString().equals("ok") ? 200 : 500, "{}"))) {
            var missing = new GatewayProperties.Provider(backup.url(""), null, "");
            var mvc = mvc(provider(qwen, ""), provider(backup, ""), missing, true, settings,
                    rule("qwen/mixed", "openai/missing", "qwen/mixed", "openai/last"),
                    rule("qwen/*", null, "deepseek/failing"));
            for (int i = 0; i < 2; i++) {
                send(mvc, CHAT, REQUEST, "risk-agent").andExpect(status().isInternalServerError());
            }
            var allOpen = send(mvc, CHAT, REQUEST, "risk-agent").andExpect(status().isServiceUnavailable())
                    .andExpect(header().string("Retry-After", "30")).andExpect(header().string(ATTEMPTS, "0"))
                    .andExpect(header().string(SERVED, "deepseek/failing"));
            assertError(allOpen, "circuit_open");
            var mixed = send(mvc, CHAT, body("qwen/mixed").toString(), "risk-agent")
                    .andExpect(status().isServiceUnavailable()).andExpect(header().doesNotExist("Retry-After"))
                    .andExpect(header().string(ATTEMPTS, "0")).andExpect(header().string(SERVED, "openai/last"));
            assertError(mixed, "provider_unavailable");
            assertThat(qwen.requests()).hasSize(2);
            assertThat(backup.requests()).hasSize(2);
        }
    }

    @Test
    void anOpenEmbeddingCircuitTellsTheClientNotToWaitForIt() throws Exception {
        try (var qwen = new FakeUpstream(req -> FakeUpstream.Reply.json(500, "{}"))) {
            var mvc = mvc(provider(qwen, ""), provider(qwen, ""), provider(qwen, ""), true,
                    new GatewayProperties.CircuitBreakerSettings(4, 2, 50, Duration.ofSeconds(30), 2));
            String request = "{\"model\":\"qwen/text-embedding-v4\",\"input\":[\"a\"]}";
            for (int i = 0; i < 2; i++) {
                send(mvc, "/v1/embeddings", request, "knowledge").andExpect(status().isInternalServerError())
                        .andExpect(header().doesNotExist("X-Should-Retry"));
            }
            assertError(send(mvc, "/v1/embeddings", request, "knowledge").andExpect(status().isServiceUnavailable())
                    .andExpect(header().string("Retry-After", "30"))
                    .andExpect(header().string("X-Should-Retry", "false")), "circuit_open");
        }
    }

    @Test
    void openPrimaryIsSkippedAndLoggedWhileAvailableFallbackSucceeds() throws Exception {
        var logger = (Logger) LoggerFactory.getLogger(ProxyController.class);
        var capture = new ListAppender<ILoggingEvent>();
        capture.start();
        logger.addAppender(capture);
        try (var qwen = new FakeUpstream(req -> FakeUpstream.Reply.json(500, "{}"));
                var backup = new FakeUpstream(req -> FakeUpstream.Reply.json(200, "{}"))) {
            var mvc = mvc(provider(qwen, ""), provider(backup, ""), provider(backup, ""), true,
                    new GatewayProperties.CircuitBreakerSettings(4, 2, 50, Duration.ofSeconds(30), 2),
                    rule("*", null, "deepseek/backup"));
            for (int i = 0; i < 2; i++) {
                send(mvc, CHAT, REQUEST, "risk-agent").andExpect(status().isOk())
                        .andExpect(header().string(ATTEMPTS, "2"));
            }
            send(mvc, CHAT, REQUEST, "risk-agent").andExpect(status().isOk())
                    .andExpect(header().string(ATTEMPTS, "1")).andExpect(header().string(SERVED, "deepseek/backup"));
            assertThat(qwen.requests()).hasSize(2);
            assertThat(backup.requests()).hasSize(3);
            assertThat(capture.list).hasSize(3).allSatisfy(event -> {
                assertThat(event.getLevel().toString()).isEqualTo("INFO");
                assertThat(event.getFormattedMessage() + event.getKeyValuePairs()).doesNotContain(KEY, PROMPT);
            });
            assertThat(fields(capture.list.getFirst())).containsAllEntriesOf(Map.of("provider", "qwen", "model", "a",
                    "servedProvider", "deepseek", "servedModel", "backup", "attempts", 2,
                    "fallbackReasons", List.of("upstream_5xx")));
            assertThat(fields(capture.list.getLast())).containsEntry("fallbackReasons", List.of("circuit_open"))
                    .containsEntry("attempts", 1);
        } finally {
            logger.detachAppender(capture);
        }
    }

    @Test
    void ignoresClientErrorsAndOversizeAndRecoversThroughHalfOpen() throws Exception {
        var logger = (Logger) LoggerFactory.getLogger(ProxyService.class);
        var capture = new ListAppender<ILoggingEvent>();
        capture.start();
        logger.addAppender(capture);
        var healthy = new AtomicBoolean(false);
        try (var upstream = new FakeUpstream(req -> switch (req.body().path("model").asString()) {
            case "invalid" -> FakeUpstream.Reply.json(422, "{}");
            case "oversized" -> FakeUpstream.Reply.json(500, " ".repeat(1025));
            default -> FakeUpstream.Reply.json(healthy.get() ? 200 : 500, "{}");
        })) {
            var all = provider(upstream, "");
            var mvc = mvc(all, all, all, true, QUICK_BREAKER);
            send(mvc, CHAT, REQUEST, "risk-agent").andExpect(status().isInternalServerError());
            send(mvc, CHAT, body("qwen/invalid").toString(), "risk-agent").andExpect(status().is(422));
            send(mvc, CHAT, body("qwen/oversized").toString(), "risk-agent").andExpect(status().isBadGateway());
            assertThat(capture.list).isEmpty();
            send(mvc, CHAT, REQUEST, "risk-agent").andExpect(status().isInternalServerError());
            send(mvc, CHAT, REQUEST, "risk-agent").andExpect(status().isServiceUnavailable());
            assertThat(upstream.requests()).hasSize(4);

            healthy.set(true);
            Thread.sleep(Duration.ofMillis(1100));
            // An ignored half-open result gives back its probe so two successes can close the circuit.
            send(mvc, CHAT, body("qwen/invalid").toString(), "risk-agent").andExpect(status().is(422));
            send(mvc, CHAT, REQUEST, "risk-agent").andExpect(status().isOk());
            assertThat(capture.list).hasSize(2);
            send(mvc, CHAT, REQUEST, "risk-agent").andExpect(status().isOk());
            assertThat(upstream.requests()).hasSize(7);
            assertThat(capture.list).extracting(ILoggingEvent::getLevel)
                    .allMatch(level -> level.toString().equals("WARN"));
            assertThat(capture.list).extracting(event -> fields(event).get("breaker"))
                    .containsExactly("qwen:chat", "qwen:chat", "qwen:chat");
            assertThat(capture.list).extracting(event -> fields(event).get("from").toString()
                            + "->" + fields(event).get("to"))
                    .containsExactly("CLOSED->OPEN", "OPEN->HALF_OPEN", "HALF_OPEN->CLOSED");
        } finally {
            logger.detachAppender(capture);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"/v1/embeddings", "/v1/reranks"})
    void nonChatEndpointHasIndependentBreakerAndNeverRoutes(String endpoint) throws Exception {
        try (var primary = new FakeUpstream(req -> FakeUpstream.Reply.json(
                    req.path().endsWith("/chat/completions") ? 200 : 500, "{}"));
                var alternate = new FakeUpstream(req -> FakeUpstream.Reply.json(200, "{}"))) {
            var qwen = provider(primary, "");
            var backup = provider(alternate, "");
            var mvc = mvc(qwen, backup, backup, true, QUICK_BREAKER, rule("*", null, "deepseek/alt"));
            for (int i = 0; i < 2; i++) {
                send(mvc, endpoint, REQUEST, "risk-agent").andExpect(status().isInternalServerError())
                        .andExpect(header().string(SERVED, "qwen/a"));
            }
            send(mvc, endpoint, REQUEST, "risk-agent").andExpect(status().isServiceUnavailable())
                    .andExpect(header().string(ATTEMPTS, "0"));
            send(mvc, CHAT, REQUEST, "risk-agent").andExpect(status().isOk());
            assertThat(primary.requests()).hasSize(3);
            assertThat(alternate.requests()).isEmpty();
        }
    }

    @ParameterizedTest
    @CsvSource({"qwen,deepseek", "qwen,openai", "deepseek,qwen", "qwen,qwen"})
    void translatesProviderFieldsAndPreservesToolPayload(String original, String destination) throws Exception {
        try (var upstream = new FakeUpstream(req -> FakeUpstream.Reply.json(
                req.body().path("model").asString().equals("a") ? 500 : 200, "{}"))) {
            var all = provider(upstream, "");
            var mvc = mvc(all, all, all, true, DEFAULT_BREAKER, rule("*", null, destination + "/b"));
            var request = body(original + "/a");
            if (original.equals("deepseek")) {
                request.set("max_completion_tokens", request.remove("max_tokens"));
            }
            send(mvc, CHAT, request.toString(), "risk-agent").andExpect(status().isOk());
            var expected = request.deepCopy().put("model", "b");
            if (!original.equals(destination)) {
                expected.remove(List.of("enable_thinking", "thinking", "reasoning_effort", "seed"));
                switch (destination) {
                    case "qwen" -> {
                        expected.put("enable_thinking", false);
                        expected.set("max_tokens", expected.remove("max_completion_tokens"));
                    }
                    case "deepseek" -> expected.putObject("thinking").put("type", "disabled");
                    case "openai" -> {
                        expected.remove(List.of("temperature", "top_p"));
                        expected.set("max_completion_tokens", expected.remove("max_tokens"));
                    }
                    default -> throw new AssertionError(destination);
                }
            }
            assertThat(upstream.requests()).hasSize(2);
            assertThat(upstream.requests().getLast().body()).isEqualTo(expected);
        }
    }

    @Test
    void rewritesCrossProviderPrimaryAndRebuildsEveryAttemptFromOriginalJson() throws Exception {
        try (var upstream = new FakeUpstream(req -> FakeUpstream.Reply.json(
                req.body().path("model").asString().equals("d") ? 200 : 500, "{}"))) {
            var all = provider(upstream, "");
            var mvc = mvc(all, all, all, true, DEFAULT_BREAKER,
                    rule("qwen/a", "deepseek/b", "qwen/c", "deepseek/d"));
            send(mvc, CHAT, REQUEST, "risk-agent").andExpect(status().isOk())
                    .andExpect(header().string(ATTEMPTS, "3"));
            var b = body("b");
            b.remove(List.of("enable_thinking", "reasoning_effort", "seed"));
            b.putObject("thinking").put("type", "disabled");
            assertThat(upstream.requests()).extracting(FakeUpstream.Request::body)
                    .containsExactly(b, body("c"), b.deepCopy().put("model", "d"));
        }
    }

    @Test
    void deduplicatesQualifiedTargetsAndReportsZeroAttemptsForValidationErrors() throws Exception {
        try (var upstream = new FakeUpstream(req -> FakeUpstream.Reply.json(500, "{}"))) {
            var all = provider(upstream, "");
            var mvc = mvc(all, all, all, true, DEFAULT_BREAKER, rule("*", "qwen/a", "QWEN/a", "qwen/A"));
            send(mvc, CHAT, REQUEST, "risk-agent").andExpect(status().isInternalServerError())
                    .andExpect(header().string(ATTEMPTS, "2"));
            assertThat(upstream.requests()).extracting(req -> req.body().path("model").asString())
                    .containsExactly("a", "A");
            for (String invalid : List.of("{", "{}", body("claude/a").toString(),
                    " ".repeat(2049))) {
                send(mvc, CHAT, invalid, "risk-agent").andExpect(status().is4xxClientError())
                        .andExpect(header().string(ATTEMPTS, "0")).andExpect(header().doesNotExist(SERVED));
            }
            send(mvc, CHAT, REQUEST, "bad caller").andExpect(status().isUnauthorized())
                    .andExpect(header().string(ATTEMPTS, "0")).andExpect(header().doesNotExist(SERVED));
            assertThat(upstream.requests()).hasSize(2);
        }
    }

    private static Map<String, Object> fields(ILoggingEvent event) {
        return event.getKeyValuePairs().stream().collect(Collectors.toMap(kv -> kv.key, kv -> kv.value));
    }

    private static GatewayProperties.Route rule(String model, String primary, String... fallbacks) {
        return new GatewayProperties.Route(null, model, primary, List.of(fallbacks));
    }

    private static ObjectNode body(String model) {
        return ((ObjectNode) FakeUpstream.JSON.readTree(REQUEST)).put("model", model);
    }

    private static GatewayProperties.Provider provider(FakeUpstream upstream, String path) {
        return new GatewayProperties.Provider(upstream.url(path), upstream.url(path), KEY);
    }

    private static String closedAddress() throws Exception {
        try (var socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            return "http://127.0.0.1:" + socket.getLocalPort();
        }
    }

    @Test
    void everyAttemptIsASpanAndTheVendorNeverSeesTheTrace() throws Exception {
        var tracer = new SimpleTracer();
        try (var primary = new FakeUpstream(req -> FakeUpstream.Reply.json(503, "{\"error\":\"vendor detail\"}"));
                var backup = new FakeUpstream(req -> FakeUpstream.Reply.json(200, "{}"))) {
            var properties = new GatewayProperties(Duration.ofSeconds(1), Duration.ofMillis(500),
                    DataSize.ofKilobytes(2), DataSize.ofKilobytes(1), provider(primary, ""), provider(backup, ""),
                    provider(backup, ""), true, List.of(rule("*", null, "deepseek/backup")), QUICK_BREAKER);
            var proxy = new ProxyService(properties, new SimpleMeterRegistry(), tracer);
            for (int i = 0; i < 3; i++) {
                proxy.route(ChatRoutes.CHAT, "risk-agent", new ModelTarget("qwen", "a"), body("qwen/a"),
                        FakeUpstream.JSON);
            }
            assertThat(primary.requests()).hasSize(2).allMatch(req -> req.traceparent() == null);
            assertThat(backup.requests()).hasSize(3).allMatch(req -> req.traceparent() == null);
        }
        assertThat(tracer.getSpans()).extracting(SimpleSpan::getName, span -> span.getTags().get("llm.gateway.outcome"),
                span -> span.getError() != null).containsExactly(
                        tuple("upstream qwen", "http_5xx", true), tuple("upstream deepseek", "success", false),
                        tuple("upstream qwen", "http_5xx", true), tuple("upstream deepseek", "success", false),
                        // The breaker is open now: no request, still a visible step.
                        tuple("upstream qwen", "circuit_open", true), tuple("upstream deepseek", "success", false));
        assertThat(tracer.getSpans()).allSatisfy(span -> assertThat(span.getTags().toString())
                .doesNotContain(PROMPT, KEY, "vendor detail"));
        assertThat(tracer.getSpans().getLast().getTags()).containsEntry("gen_ai.provider.name", "deepseek")
                .containsEntry("gen_ai.request.model", "backup").containsEntry("llm.gateway.endpoint", "chat")
                .containsEntry("http.response.status_code", "200");
    }

    private static MockMvc mvc(GatewayProperties.Provider qwen, GatewayProperties.Provider deepseek,
            GatewayProperties.Provider openai, boolean enabled, GatewayProperties.CircuitBreakerSettings settings,
            GatewayProperties.Route... routes) {
        var properties = new GatewayProperties(Duration.ofSeconds(1), Duration.ofMillis(500), DataSize.ofKilobytes(2),
                DataSize.ofKilobytes(1), qwen, deepseek, openai, enabled, List.of(routes), settings);
        return MockMvcBuilders.standaloneSetup(
                new ProxyController(new ProxyService(properties), FakeUpstream.JSON, properties,
                        new CallerRateLimits(RateLimitSettings.disabled(), null, Clock.systemUTC()),
                        MemoryResponseCache.disabled(),
                        new PromptRedactor(FakeUpstream.JSON, true, PromptRedactor.DEFAULT_TYPES), Optional.empty())).build();
    }

    private static ResultActions send(MockMvc mvc, String path, String body, String caller) throws Exception {
        return mvc.perform(post(path).contentType(MediaType.APPLICATION_JSON).content(body)
                .header("X-Caller-Id", caller));
    }

    private static void assertError(ResultActions result, String code) throws Exception {
        var body = result.andReturn().getResponse().getContentAsByteArray();
        assertThat(FakeUpstream.JSON.readTree(body).path("error").path("code").asString()).isEqualTo(code);
    }
}
