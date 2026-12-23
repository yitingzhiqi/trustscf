package io.github.yitingzhiqi.trustscf.llmgateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.util.unit.DataSize;

class ProxyRateLimitTest {

    private static final String CHAT = "/v1/chat/completions";
    private static final String EMBED = "/v1/embeddings";
    private static final String RERANK = "/v1/reranks";
    private static final String LIMIT = "X-RateLimit-Limit-Requests";
    private static final String REQUESTS = "X-RateLimit-Remaining-Requests";
    private static final String TOKENS = "X-RateLimit-Remaining-Tokens";
    private static final String CALLER = "risk-agent";
    private static final String PROMPT = "synthetic-rate-limit-prompt";
    private static final String KEY = "synthetic-rate-limit-upstream-key";
    private static final String PASSWORD = "synthetic-rate-limit-redis-password";
    private static final String REQUEST = """
            {"model":"qwen/test","messages":[{"role":"user","content":"%s"}]}
            """.formatted(PROMPT);

    private final RateLimitTestClock clock = new RateLimitTestClock();
    private final MemoryLimiter memory = new MemoryLimiter();

    @Test
    void rpmIsSharedAcrossEndpointsAndResetsNextMinute() throws Exception {
        clock.set("2026-12-10T12:02:42.500Z");
        try (var gateway = gateway(true, request -> usage(200, 1), request -> usage(200, 1))) {
            for (String endpoint : List.of(CHAT, EMBED, RERANK)) {
                send(gateway.mvc, endpoint, CALLER, REQUEST).andExpect(status().isOk())
                        .andExpect(header().doesNotExist(LIMIT))
                        .andExpect(header().doesNotExist(REQUESTS))
                        .andExpect(header().doesNotExist(TOKENS));
            }
            send(gateway.mvc, CHAT, CALLER, REQUEST).andExpect(status().isTooManyRequests())
                    .andExpect(jsonPath("$.error.code").value("rate_limited"))
                    .andExpect(jsonPath("$.error.type").value("rate_limit_error"))
                    .andExpect(header().string("Retry-After", "18"))
                    .andExpect(header().string(LIMIT, "3"))
                    .andExpect(header().string(REQUESTS, "0"))
                    .andExpect(header().string(TOKENS, "97"))
                    .andExpect(header().string("X-Gateway-Attempts", "0"));
            assertThat(gateway.primary.requests()).hasSize(3);
            assertThat(gateway.backup.requests()).isEmpty();
            send(gateway.mvc, CHAT, "knowledge", REQUEST).andExpect(status().isOk());
            clock.set("2026-12-10T12:03:00Z");
            send(gateway.mvc, CHAT, CALLER, REQUEST).andExpect(status().isOk());
            assertThat(gateway.primary.requests()).hasSize(5);
        }
    }

    @Test
    void quotaRejectsWithoutIncrementingAndResetsNextUtcDay() throws Exception {
        try (var gateway = gateway(true, request -> usage(200, 60), request -> usage(200, 1))) {
            send(gateway.mvc, CHAT, CALLER, REQUEST).andExpect(status().isOk());
            send(gateway.mvc, EMBED, CALLER, REQUEST).andExpect(status().isOk());
            send(gateway.mvc, RERANK, CALLER, REQUEST).andExpect(status().isTooManyRequests())
                    .andExpect(jsonPath("$.error.code").value("quota_exceeded"))
                    .andExpect(header().string("Retry-After", "18"))
                    .andExpect(header().string(LIMIT, "3"))
                    .andExpect(header().string(REQUESTS, "1"))
                    .andExpect(header().string(TOKENS, "0"));
            assertThat(memory.requests.values()).containsExactly(2L);
            assertThat(gateway.primary.requests()).hasSize(2);
            assertThat(gateway.backup.requests()).isEmpty();
            clock.set("2026-12-11T00:00:00Z");
            send(gateway.mvc, CHAT, CALLER, REQUEST).andExpect(status().isOk());
        }
    }

    @Test
    void inFlightRequestChargesTheUtcDayOfItsCheck() throws Exception {
        clock.set("2026-12-10T23:59:59Z");
        try (var gateway = gateway(true, request -> {
            clock.set("2026-12-11T00:00:01Z");
            return usage(200, 60);
        }, request -> usage(200, 1))) {
            send(gateway.mvc, CHAT, CALLER, REQUEST).andExpect(status().isOk());
            assertThat(memory.tokens).containsExactlyEntriesOf(Map.of("test:rl:tok:risk-agent:20261210", 60L));
        }
    }

    @Test
    void onlyChargesFinalSuccessAndLogsTokenFallbackAndMissingUsage() throws Exception {
        var primary = new AtomicReference<>(usage(500, 99));
        var backup = new AtomicReference<>(usage(200, 11));
        try (var gateway = gateway(true, request -> primary.get(), request -> backup.get());
                var logs = new Logs(ProxyController.class)) {
            send(gateway.mvc, CHAT, CALLER, REQUEST).andExpect(status().isOk())
                    .andExpect(header().string("X-Gateway-Attempts", "2"));
            assertThat(memory.requests.values()).containsExactly(1L);
            assertThat(memory.tokens.values()).containsExactly(11L);
            assertThat(logs.fields()).containsAllEntriesOf(
                    Map.of("rateLimit", "allowed", "chargedTokens", 11L, "usageMissing", false));

            primary.set(usage(400, 99));
            send(gateway.mvc, CHAT, CALLER, REQUEST).andExpect(status().isBadRequest());
            assertThat(gateway.backup.requests()).hasSize(1);
            primary.set(usage(500, 99));
            backup.set(usage(503, 99));
            send(gateway.mvc, CHAT, CALLER, REQUEST).andExpect(status().isServiceUnavailable());
            assertThat(memory.tokens.values()).containsExactly(11L);

            clock.set("2026-12-10T23:58:00Z");
            primary.set(FakeUpstream.Reply.json(200, """
                    {"usage":{"prompt_tokens":4,"completion_tokens":6},"response":"synthetic-private-response"}
                    """));
            send(gateway.mvc, EMBED, CALLER, REQUEST).andExpect(status().isOk());
            assertThat(memory.tokens.values()).containsExactly(21L);
            assertThat(logs.fields()).containsEntry("chargedTokens", 10L).containsEntry("usageMissing", false);
            primary.set(FakeUpstream.Reply.json(200, "{}"));
            send(gateway.mvc, RERANK, CALLER, REQUEST).andExpect(status().isOk());
            assertThat(memory.tokens.values()).containsExactly(21L);
            assertThat(logs.fields()).containsEntry("chargedTokens", 0L).containsEntry("usageMissing", true);
            assertThat(logs.render()).doesNotContain(PROMPT, KEY, PASSWORD, "synthetic-private-response");
        }
    }

    @Test
    void localValidationAndDisabledModeDoNotTouchTheCounters() throws Exception {
        try (var gateway = gateway(true, request -> usage(200, 7), request -> usage(200, 7))) {
            send(gateway.mvc, CHAT, null, REQUEST).andExpect(status().isUnauthorized());
            send(gateway.mvc, CHAT, CALLER, " ".repeat(1025)).andExpect(status().isContentTooLarge());
            send(gateway.mvc, RERANK, CALLER, """
                    {"model":"qwen/test","stream":true}
                    """).andExpect(status().isBadRequest());
            send(gateway.mvc, CHAT, CALLER, """
                    {"model":"claude/test"}
                    """).andExpect(status().isBadRequest());
            assertThat(memory.requests).isEmpty();
            assertThat(memory.tokens).isEmpty();
            assertThat(gateway.primary.requests()).isEmpty();
        }

        try (var gateway = gateway(false, request -> usage(200, 7), request -> usage(200, 7));
                var logs = new Logs(ProxyController.class)) {
            send(gateway.mvc, CHAT, CALLER, REQUEST).andExpect(status().isOk());
            assertThat(memory.requests).isEmpty();
            assertThat(memory.tokens).isEmpty();
            assertThat(logs.fields()).containsEntry("rateLimit", "disabled").containsEntry("chargedTokens", 0L);
        }
    }

    @Test
    void redisErrorsFailOpenWithPhaseAndWithoutLoggingCredentials() throws Exception {
        try (var gateway = gateway(true, request -> usage(200, 7), request -> usage(200, 7));
                var requests = new Logs(ProxyController.class);
                var warnings = new Logs(CallerRateLimits.class)) {
            memory.failCheck = true;
            long start = System.nanoTime();
            send(gateway.mvc, CHAT, CALLER, REQUEST).andExpect(status().isOk());
            assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(3));
            assertThat(memory.tokens).isEmpty();
            assertThat(requests.fields()).containsEntry("rateLimit", "unavailable").containsEntry("chargedTokens", 0L);
            assertThat(warnings.fields()).containsAllEntriesOf(Map.of("event", "rate_limit_unavailable",
                    "phase", "check", "exception", "DataAccessResourceFailureException"));

            memory.failCheck = false;
            memory.failCharge = true;
            send(gateway.mvc, CHAT, CALLER, REQUEST).andExpect(status().isOk());
            assertThat(requests.fields()).containsEntry("rateLimit", "allowed").containsEntry("chargedTokens", 0L);
            assertThat(warnings.fields()).containsEntry("phase", "charge");
            assertThat(warnings.render() + requests.render()).doesNotContain(PROMPT, KEY, PASSWORD);
        }
    }

    private TestGateway gateway(boolean enabled, Function<FakeUpstream.Request, FakeUpstream.Reply> primary,
            Function<FakeUpstream.Request, FakeUpstream.Reply> backup) {
        return new TestGateway(enabled, primary, backup);
    }

    private static FakeUpstream.Reply usage(int status, int tokens) {
        return FakeUpstream.Reply.json(status, "{\"usage\":{\"total_tokens\":" + tokens + "}}");
    }

    private static ResultActions send(MockMvc mvc, String endpoint, String caller, String body) throws Exception {
        var request = post(endpoint).contentType("application/json").content(body);
        if (caller != null) {
            request.header("X-Caller-Id", caller);
        }
        return mvc.perform(request);
    }

    private final class TestGateway implements AutoCloseable {

        private final FakeUpstream primary;
        private final FakeUpstream backup;
        private final ProxyService service;
        private final MockMvc mvc;

        private TestGateway(boolean enabled, Function<FakeUpstream.Request, FakeUpstream.Reply> primary,
                Function<FakeUpstream.Request, FakeUpstream.Reply> backup) {
            this.primary = new FakeUpstream(primary);
            this.backup = new FakeUpstream(backup);
            var settings = new RateLimitSettings(enabled, "test", new RateLimitSettings.Limits(3, 100), Map.of());
            var circuit = new GatewayProperties.CircuitBreakerSettings(20, 10, 50, Duration.ofSeconds(30), 3);
            var providersRoute = new GatewayProperties.Route(List.of(), "qwen/*", null, List.of("deepseek/test"));
            var properties = new GatewayProperties(Duration.ofSeconds(1), Duration.ofSeconds(2),
                    DataSize.ofKilobytes(1), DataSize.ofKilobytes(2),
                    new GatewayProperties.Provider(this.primary.url("/v1"), this.primary.url("/v1"), KEY),
                    new GatewayProperties.Provider(this.backup.url("/v1"), null, KEY), null,
                    true, List.of(providersRoute), circuit);
            service = new ProxyService(properties);
            mvc = MockMvcBuilders.standaloneSetup(new ProxyController(service, FakeUpstream.JSON, properties,
                    new CallerRateLimits(settings, memory, clock), MemoryResponseCache.disabled(),
                        new PromptRedactor(FakeUpstream.JSON, true, PromptRedactor.DEFAULT_TYPES), Optional.empty())).build();
        }

        @Override
        public void close() {
            service.closeTransport();
            primary.close();
            backup.close();
        }
    }

    private static final class MemoryLimiter implements CallerRateLimiter {

        private final Map<String, Long> requests = new HashMap<>();
        private final Map<String, Long> tokens = new HashMap<>();
        private boolean failCheck;
        private boolean failCharge;

        @Override
        public Counters check(String requestKey, String tokenKey, int tokenLimit) {
            if (failCheck) {
                throw new DataAccessResourceFailureException(PASSWORD);
            }
            long used = tokens.getOrDefault(tokenKey, 0L);
            long requestsUsed = used >= tokenLimit ? requests.getOrDefault(requestKey, 0L)
                    : requests.merge(requestKey, 1L, Long::sum);
            return new Counters(requestsUsed, used);
        }

        @Override
        public void charge(String tokenKey, long count) {
            if (failCharge) {
                throw new DataAccessResourceFailureException(PASSWORD);
            }
            tokens.merge(tokenKey, count, Long::sum);
        }
    }

    private static final class Logs implements AutoCloseable {

        private final Logger logger;
        private final ListAppender<ILoggingEvent> appender = new ListAppender<>();

        private Logs(Class<?> source) {
            logger = (Logger) LoggerFactory.getLogger(source);
            appender.start();
            logger.addAppender(appender);
        }

        Map<String, Object> fields() {
            var result = new HashMap<String, Object>();
            appender.list.getLast().getKeyValuePairs().forEach(pair -> result.put(pair.key, pair.value));
            return result;
        }

        String render() {
            return appender.list.stream().map(event -> event.getFormattedMessage() + event.getKeyValuePairs()
                    + event.getThrowableProxy()).toList().toString();
        }

        @Override
        public void close() {
            logger.detachAppender(appender);
            appender.stop();
        }
    }
}
