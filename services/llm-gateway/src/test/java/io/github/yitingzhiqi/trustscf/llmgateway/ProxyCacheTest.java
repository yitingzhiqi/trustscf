package io.github.yitingzhiqi.trustscf.llmgateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.util.unit.DataSize;
import tools.jackson.databind.node.ObjectNode;

class ProxyCacheTest {

    private static final String CHAT = "/v1/chat/completions";
    private static final String EMBED = "/v1/embeddings";
    private static final String RERANK = "/v1/reranks";
    private static final String HEADER = "X-Gateway-Cache";
    private static final String CALLER = "knowledge";
    private static final String PROMPT = "synthetic-cache-prompt";
    private static final String KEY = "synthetic-cache-upstream-key";
    private static final String PASSWORD = "synthetic-cache-redis-password";
    private static final String RESPONSE_MARKER = "synthetic-cache-response";
    private static final String BODY = """
            {"model":"qwen/test","input":"%s"}""".formatted(PROMPT);
    private static final String CHAT_BODY = """
            {"model":"qwen/test","temperature":0.0,"n":1}""";
    private static final String RESPONSE = """
            {"data":"%s","usage":{"prompt_tokens":2,"completion_tokens":3,"total_tokens":5}}
            """.formatted(RESPONSE_MARKER);

    private final RateLimitTestClock clock = new RateLimitTestClock();
    private final MemoryResponseCache memory = new MemoryResponseCache(clock);
    private final TestLimiter limiter = new TestLimiter();
    private final CacheSettings settings = new CacheSettings(true, "test", Duration.ofSeconds(10),
            Duration.ofSeconds(30), DataSize.ofBytes(256));

    @Test
    void embeddingsHitReturnsSameBytesAndLogsUsageWithoutChargingTokens() throws Exception {
        try (var gateway = gateway(request -> reply(200)); var logs = new Logs(ProxyController.class)) {
            var first = gateway.send(EMBED, CALLER, BODY);
            assertThat(first.getHeader(HEADER)).isEqualTo("miss");
            var second = gateway.send(EMBED, CALLER,
                    "{ \"input\": \"" + PROMPT + "\", \"model\": \"qwen/test\" }");
            assertThat(second.getHeader(HEADER)).isEqualTo("hit");
            assertThat(second.getStatus()).isEqualTo(first.getStatus()).isEqualTo(200);
            assertThat(second.getContentType()).isEqualTo(first.getContentType());
            assertThat(second.getContentAsByteArray()).isEqualTo(first.getContentAsByteArray());
            assertThat(second.getHeader("X-Gateway-Served-Model")).isEqualTo("qwen/test");
            assertThat(second.getHeader("X-Gateway-Attempts")).isEqualTo("0");
            assertThat(gateway.primary.requests()).hasSize(1);
            assertThat(limiter.requests.values()).containsExactly(2L);
            assertThat(limiter.tokens.values()).containsExactly(5L);
            assertThat(logs.fields()).containsAllEntriesOf(Map.of("cache", "hit", "chargedTokens", 0L,
                    "attempts", 0, "fallbackReasons", List.of(), "promptTokens", 2L,
                    "completionTokens", 3L, "totalTokens", 5L));
            assertThat(logs.render()).doesNotContain(PROMPT, KEY, PASSWORD, RESPONSE_MARKER, "test:cache:");
            var rejected = gateway.send(EMBED, CALLER, BODY);
            assertThat(rejected.getStatus()).isEqualTo(429);
            assertThat(rejected.getHeader(HEADER)).isNull();
            assertThat(errorCode(rejected)).isEqualTo("rate_limited");
            assertThat(gateway.primary.requests()).hasSize(1);
        }
    }

    @Test
    void endpointCallerAndAnyChangedValueHaveSeparateEntries() throws Exception {
        try (var gateway = gateway(request -> reply(200), false, null)) {
            assertThat(gateway.send(EMBED, CALLER, BODY).getHeader(HEADER)).isEqualTo("miss");
            assertThat(gateway.send(EMBED, "risk-agent", BODY).getHeader(HEADER)).isEqualTo("miss");
            assertThat(gateway.send(EMBED, CALLER, BODY.replace(PROMPT, PROMPT + "!"))
                    .getHeader(HEADER)).isEqualTo("miss");
            assertThat(gateway.send(RERANK, CALLER, BODY).getHeader(HEADER)).isEqualTo("miss");
            assertThat(gateway.send(RERANK, CALLER, BODY).getHeader(HEADER)).isEqualTo("hit");
            assertThat(gateway.primary.requests()).hasSize(4);
        }
    }

    @Test
    void deterministicChatAndEmbeddingsExpireIndependently() throws Exception {
        clock.set("2026-12-11T00:00:00Z");
        try (var gateway = gateway(request -> reply(200), false, null)) {
            assertThat(gateway.send(CHAT, CALLER, CHAT_BODY).getHeader(HEADER)).isEqualTo("miss");
            assertThat(gateway.send(CHAT, CALLER, CHAT_BODY).getHeader(HEADER)).isEqualTo("hit");
            assertThat(gateway.send(EMBED, CALLER, BODY).getHeader(HEADER)).isEqualTo("miss");
            clock.set("2026-12-11T00:00:10Z");
            assertThat(gateway.send(CHAT, CALLER, CHAT_BODY).getHeader(HEADER)).isEqualTo("miss");
            assertThat(gateway.send(EMBED, CALLER, BODY).getHeader(HEADER)).isEqualTo("hit");
            clock.set("2026-12-11T00:00:30Z");
            assertThat(gateway.send(EMBED, CALLER, BODY).getHeader(HEADER)).isEqualTo("miss");
            assertThat(gateway.primary.requests()).hasSize(4);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"", ",\"temperature\":0.7", ",\"temperature\":0,\"n\":2", ",\"temperature\":\"0\"",
            ",\"temperature\":0,\"n\":null"})
    void otherChatRequestsSkipCaching(String fields) throws Exception {
        String body = "{\"model\":\"qwen/test\"" + fields + "}";
        try (var gateway = gateway(request -> reply(200))) {
            for (int i = 0; i < 2; i++) {
                assertThat(gateway.send(CHAT, CALLER, body).getHeader(HEADER)).isEqualTo("skip");
            }
            assertThat(gateway.primary.requests()).hasSize(2);
        }
    }

    @Test
    void forwardsNumbersBeyondJacksonPlainDecimalLimit() throws Exception {
        String body = "{\"model\":\"qwen/test\",\"input\":1e100000}";
        try (var gateway = gateway(request -> reply(200))) {
            var response = gateway.send(EMBED, CALLER, body);
            assertThat(response.getStatus()).isEqualTo(200);
            assertThat(response.getHeader(HEADER)).isEqualTo("skip");
            assertThat(gateway.primary.requests()).hasSize(1);
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {400, 503})
    void upstreamErrorsAreNotCached(int status) throws Exception {
        try (var gateway = gateway(request -> reply(status))) {
            for (int i = 0; i < 2; i++) {
                var response = gateway.send(EMBED, CALLER, BODY);
                assertThat(response.getStatus()).isEqualTo(status);
                assertThat(response.getHeader(HEADER)).isEqualTo("miss");
            }
            assertThat(gateway.primary.requests()).hasSize(2);
        }
    }

    @Test
    void gatewayResponseToUpstreamFailureReportsCacheMissWithoutStoring() throws Exception {
        String oversized = "{\"data\":\"" + "x".repeat(4096) + "\"}";
        var body = (ObjectNode) FakeUpstream.JSON.readTree(BODY);
        String key = CacheKeys.key(settings.keyPrefix(), "/embeddings", CALLER, body);
        try (var gateway = gateway(request -> FakeUpstream.Reply.json(200, oversized));
                var logs = new Logs(ProxyController.class)) {
            for (int i = 0; i < 2; i++) {
                var response = gateway.send(EMBED, CALLER, BODY);
                assertThat(response.getStatus()).isEqualTo(502);
                assertThat(errorCode(response)).isEqualTo("upstream_body_too_large");
                assertThat(response.getHeader(HEADER)).isEqualTo("miss");
                assertThat(logs.fields()).containsEntry("cache", response.getHeader(HEADER));
                assertThat(memory.lookup(key)).isNull();
            }
            assertThat(gateway.primary.requests()).hasSize(2);
        }
    }

    @Test
    void successfulFallbackIsNotCached() throws Exception {
        var status = new AtomicInteger(500);
        try (var gateway = gateway(request -> reply(status.get()), true, request -> reply(200))) {
            var first = gateway.send(CHAT, CALLER, CHAT_BODY);
            assertThat(first.getHeader(HEADER)).isEqualTo("miss");
            assertThat(first.getHeader("X-Gateway-Served-Model")).isEqualTo("deepseek/backup");
            assertThat(first.getHeader("X-Gateway-Attempts")).isEqualTo("2");
            status.set(200);
            var second = gateway.send(CHAT, CALLER, CHAT_BODY);
            assertThat(second.getHeader(HEADER)).isEqualTo("miss");
            assertThat(second.getHeader("X-Gateway-Served-Model")).isEqualTo("qwen/test");
            assertThat(gateway.primary.requests()).hasSize(2);
            assertThat(gateway.backup.requests()).hasSize(1);
        }
    }

    @Test
    void tooLargeResponseIsForwardedButNotCached() throws Exception {
        String oversized = "{\"data\":\"" + "x".repeat(256) + "\"}";
        try (var gateway = gateway(request -> FakeUpstream.Reply.json(200, oversized));
                var logs = new Logs(ProxyController.class)) {
            for (int i = 0; i < 2; i++) {
                var response = gateway.send(EMBED, CALLER, BODY);
                assertThat(response.getContentAsByteArray()).isEqualTo(oversized.getBytes(StandardCharsets.UTF_8));
                assertThat(response.getHeader(HEADER)).isEqualTo("miss");
                assertThat(logs.fields()).containsEntry("cache", "too_large");
            }
            assertThat(gateway.primary.requests()).hasSize(2);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"no-cache", "private, No-Store"})
    void bypassReadsAndWritesNeitherEmptyNorPopulatedCache(String directive) throws Exception {
        var status = new AtomicInteger(200);
        try (var gateway = gateway(request -> reply(status.get()), false, null)) {
            assertThat(gateway.send(EMBED, CALLER, BODY, directive).getHeader(HEADER)).isEqualTo("bypass");
            assertThat(gateway.send(EMBED, CALLER, BODY).getHeader(HEADER)).isEqualTo("miss");
            status.set(201);
            var bypass = gateway.send(EMBED, CALLER, BODY, directive);
            assertThat(bypass.getHeader(HEADER)).isEqualTo("bypass");
            assertThat(bypass.getStatus()).isEqualTo(201);
            var hit = gateway.send(EMBED, CALLER, BODY);
            assertThat(hit.getHeader(HEADER)).isEqualTo("hit");
            assertThat(hit.getStatus()).isEqualTo(200);
            assertThat(gateway.primary.requests()).hasSize(3);
        }
    }

    @Test
    void disabledAndRejectedRequestsDoNotAccessCache() throws Exception {
        var cache = new FailingCache(true);
        try (var gateway = new TestGateway(request -> reply(200), null, true, MemoryResponseCache.disabled())) {
            for (int i = 0; i < 2; i++) {
                assertThat(gateway.send(EMBED, CALLER, BODY).getHeader(HEADER)).isEqualTo("disabled");
            }
            assertThat(gateway.primary.requests()).hasSize(2);
        }
        try (var gateway = new TestGateway(request -> reply(200), null, true,
                new ResponseCaches(settings, cache, clock))) {
            var invalid = gateway.send(EMBED, CALLER, "{\"model\":\"qwen/test\",\"stream\":true}");
            assertThat(invalid.getStatus()).isEqualTo(400);
            assertThat(invalid.getHeader(HEADER)).isNull();
            assertThat(cache.lookups).isZero();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void redisLookupOrStoreFailOpenAndLogOnlyExceptionType(boolean lookupFails) throws Exception {
        var cache = new FailingCache(lookupFails);
        try (var gateway = new TestGateway(request -> reply(200), null, true,
                new ResponseCaches(settings, cache, clock));
                var requests = new Logs(ProxyController.class);
                var warnings = new Logs(ResponseCaches.class)) {
            long start = System.nanoTime();
            var response = gateway.send(EMBED, CALLER, BODY);
            assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(3));
            assertThat(response.getStatus()).isEqualTo(200);
            assertThat(response.getHeader(HEADER)).isEqualTo("unavailable");
            assertThat(requests.fields()).containsEntry("cache", "unavailable");
            assertThat(warnings.fields(0)).containsAllEntriesOf(Map.of("event", "cache_unavailable",
                    "phase", lookupFails ? "lookup" : "store", "exception", "DataAccessResourceFailureException"));
            assertThat(warnings.render() + requests.render())
                    .doesNotContain(PROMPT, KEY, PASSWORD, RESPONSE_MARKER, "test:cache:");
        }
    }

    private TestGateway gateway(Function<FakeUpstream.Request, FakeUpstream.Reply> primary) {
        return gateway(primary, true, null);
    }

    private TestGateway gateway(Function<FakeUpstream.Request, FakeUpstream.Reply> primary, boolean rateLimit,
            Function<FakeUpstream.Request, FakeUpstream.Reply> backup) {
        return new TestGateway(primary, backup, rateLimit, new ResponseCaches(settings, memory, clock));
    }

    private static FakeUpstream.Reply reply(int status) {
        return FakeUpstream.Reply.json(status, RESPONSE);
    }

    private static String errorCode(MockHttpServletResponse response) {
        return FakeUpstream.JSON.readTree(response.getContentAsByteArray()).path("error").path("code").stringValue();
    }

    private final class TestGateway implements AutoCloseable {

        private final FakeUpstream primary;
        private final FakeUpstream backup;
        private final ProxyService service;
        private final MockMvc mvc;

        TestGateway(Function<FakeUpstream.Request, FakeUpstream.Reply> primaryScript,
                Function<FakeUpstream.Request, FakeUpstream.Reply> backupScript, boolean rateLimit,
                ResponseCaches caches) {
            primary = new FakeUpstream(primaryScript);
            backup = backupScript == null ? null : new FakeUpstream(backupScript);
            var routing = backup == null ? List.<GatewayProperties.Route>of()
                    : List.of(new GatewayProperties.Route(List.of(), "qwen/*", null, List.of("deepseek/backup")));
            var properties = new GatewayProperties(Duration.ofSeconds(1), Duration.ofSeconds(2),
                    DataSize.ofKilobytes(2), DataSize.ofKilobytes(2),
                    new GatewayProperties.Provider(primary.url("/v1"), primary.url("/v1"), KEY),
                    backup == null ? null : new GatewayProperties.Provider(backup.url("/v1"), null, KEY),
                    null, true, routing, new GatewayProperties.CircuitBreakerSettings(20, 10, 50,
                            Duration.ofSeconds(30), 3));
            service = new ProxyService(properties);
            var rateSettings = new RateLimitSettings(rateLimit, "test", new RateLimitSettings.Limits(2, 100), Map.of());
            mvc = MockMvcBuilders.standaloneSetup(new ProxyController(service, FakeUpstream.JSON, properties,
                    new CallerRateLimits(rateSettings, limiter, clock), caches,
                        new PromptRedactor(FakeUpstream.JSON, true, PromptRedactor.DEFAULT_TYPES), Optional.empty())).build();
        }

        MockHttpServletResponse send(String path, String caller, String body, String... cacheControl) throws Exception {
            var request = post(path).contentType("application/json").content(body).header("X-Caller-Id", caller);
            for (String directive : cacheControl) {
                request.header(HttpHeaders.CACHE_CONTROL, directive);
            }
            return mvc.perform(request).andReturn().getResponse();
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

    private static final class TestLimiter implements CallerRateLimiter {

        private final Map<String, Long> requests = new HashMap<>();
        private final Map<String, Long> tokens = new HashMap<>();

        @Override
        public Counters check(String requestKey, String tokenKey, int tokenLimit) {
            return new Counters(requests.merge(requestKey, 1L, Long::sum), tokens.getOrDefault(tokenKey, 0L));
        }

        @Override
        public void charge(String tokenKey, long count) {
            tokens.merge(tokenKey, count, Long::sum);
        }
    }

    private static final class FailingCache implements ResponseCache {

        private final boolean lookupFails;
        private int lookups;

        FailingCache(boolean lookupFails) {
            this.lookupFails = lookupFails;
        }

        @Override
        public Entry lookup(String key) {
            lookups++;
            if (lookupFails) {
                throw new DataAccessResourceFailureException(PASSWORD);
            }
            return null;
        }

        @Override
        public void store(String key, Entry entry, Duration ttl) {
            throw new DataAccessResourceFailureException(PASSWORD);
        }
    }

    private static final class Logs implements AutoCloseable {

        private final Logger logger;
        private final ListAppender<ILoggingEvent> appender = new ListAppender<>();

        Logs(Class<?> source) {
            logger = (Logger) LoggerFactory.getLogger(source);
            appender.start();
            logger.addAppender(appender);
        }

        Map<String, Object> fields() {
            return fields(appender.list.size() - 1);
        }

        Map<String, Object> fields(int index) {
            var fields = new HashMap<String, Object>();
            appender.list.get(index).getKeyValuePairs().forEach(pair -> fields.put(pair.key, pair.value));
            return fields;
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
