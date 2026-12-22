package io.github.yitingzhiqi.trustscf.llmgateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.util.unit.DataSize;

@ExtendWith(OutputCaptureExtension.class)
class BillingUsageTest {

    private static final String CALLER = "knowledge";
    private static final String CHAT = "/v1/chat/completions";
    private static final String KEY = "synthetic-billing-upstream-key";
    private static final String PROMPT = "synthetic-private-prompt";
    private static final String OK = """
            {"usage":{"prompt_tokens":1000,"completion_tokens":200,"total_tokens":1200},
             "content":"synthetic-private-answer"}
            """;
    private static final String BODY = """
            {"model":"qwen/primary","temperature":0,"messages":[{"role":"user","content":"%s"}]}
            """.formatted(PROMPT);
    private static final List<BillingSettings.Price> PRICES = List.of(price("qwen/primary", "CNY", "0.8", "2"),
            price("deepseek/backup", "CNY", "1", "4"), price("qwen/rank", "CNY", "0.5", "0"));

    @Test
    void completionLogUsesTheStoredUsageId(CapturedOutput output) throws Exception {
        var store = new MemoryStore();
        try (var gateway = new Gateway(store::insert, false, false, KEY)) {
            assertThat(gateway.send(CHAT, null, BODY).getStatus()).isEqualTo(401);
            assertThat(gateway.send(CHAT, CALLER, BODY).getStatus()).isEqualTo(200);
        }
        assertThat(store.rows).hasSize(1);
        assertThat(output.getAll().lines().filter(line -> line.contains("usageRecordId=")))
                .singleElement().asString().contains("usageRecordId=\"" + store.rows.getFirst().requestId() + "\"",
                        "LLM gateway request");
    }

    @Test
    void recordsCombinedCostAndCacheSavingsWithoutChangingProxyResponse(CapturedOutput output) throws Exception {
        var store = new MemoryStore();
        try (var gateway = new Gateway(store::insert, false, true, KEY)) {
            var first = gateway.send(CHAT, CALLER, BODY);
            var second = gateway.send(CHAT, CALLER, BODY);
            assertThat(first.getContentAsString()).isEqualTo(second.getContentAsString()).isEqualTo(OK);
            assertThat(first.getHeader("X-Gateway-Cache")).isEqualTo("miss");
            assertThat(second.getHeader("X-Gateway-Cache")).isEqualTo("hit");
            assertThat(gateway.primary.requests()).hasSize(1);
            assertThat(store.rows).hasSize(2);
            var called = store.rows.getFirst();
            var cached = store.rows.getLast();
            assertThat(called.cost()).isEqualTo(new BigDecimal("0.00120000"));
            assertThat(called.inputPrice()).isEqualByComparingTo("0.8");
            assertThat(called.outputPrice()).isEqualByComparingTo("2");
            assertThat(called.currency()).isEqualTo("CNY");
            assertThat(called.tokens()).isEqualTo(new UsageRecord.Tokens(1000L, 200L, 1200L));
            assertThat(called.createdAt().toString()).isEqualTo("2026-12-11T00:00:00.123");
            assertThat(called.usageDate()).isEqualTo(LocalDate.of(2026, 12, 11));
            assertThat(cached.requestId()).isNotEqualTo(called.requestId());
            assertThat(cached.cost()).isEqualTo(new BigDecimal("0.00000000"));
            assertThat(cached.savedCost()).isEqualTo(called.cost());
            assertThat(cached.tokens()).isEqualTo(called.tokens());
            assertThat(cached.cache()).isEqualTo("hit");
            assertThat(cached.attempts()).isZero();
            assertThat(output.getAll()).contains("cache=\"miss\" redactions=\"{}\" chargedTokens=\"0\""
                    + " cost=\"0.00120000\" currency=\"CNY\" priceMissing=\"false\"")
                    .doesNotContain(PROMPT, KEY, "synthetic-private-answer");
        }
    }

    @Test
    void chargesTheFallbackAndUsesInputRateForTotalOnly(CapturedOutput output) throws Exception {
        var store = new MemoryStore();
        try (var gateway = new Gateway(store::insert, false, false, KEY)) {
            gateway.reply.set(FakeUpstream.Reply.json(500, "{}"));
            assertThat(gateway.send(CHAT, CALLER, BODY).getStatus()).isEqualTo(200);
            var fallback = store.rows.getFirst();
            assertThat(fallback.requested()).isEqualTo(ModelTarget.parse("qwen/primary"));
            assertThat(fallback.served()).isEqualTo(ModelTarget.parse("deepseek/backup"));
            assertThat(fallback.cost()).isEqualTo(new BigDecimal("0.00180000"));
            assertThat(fallback.attempts()).isEqualTo(2);

            gateway.reply.set(FakeUpstream.Reply.json(200, "{\"usage\":{\"total_tokens\":3}}"));
            gateway.send("/v1/reranks", CALLER, "{\"model\":\"qwen/rank\"}");
            var rank = store.rows.getLast();
            assertThat(rank.tokens()).isEqualTo(new UsageRecord.Tokens(null, null, 3L));
            assertThat(rank.cost()).isEqualTo(new BigDecimal("0.00000150"));

            String unknown = BODY.replace("qwen/primary", "qwen/unpriced");
            gateway.send(CHAT, CALLER, unknown);
            gateway.send(CHAT, CALLER, unknown);
            assertThat(store.rows.getLast().priceMissing()).isTrue();
            assertThat(store.rows.getLast().cost()).isNull();
            assertThat(output.getAll().lines().filter(line -> line.contains("event=\"price_missing\""))).hasSize(1);
            gateway.clock.instant.getAndUpdate(now -> now.plusSeconds(60));
            gateway.send(CHAT, CALLER, unknown);
            assertThat(output.getAll().lines().filter(line -> line.contains("event=\"price_missing\""))).hasSize(2);
        }
    }

    @Test
    void logsUnknownUsageAndCacheSavingsRemainUnknown() throws Exception {
        var store = new MemoryStore();
        try (var gateway = new Gateway(store::insert, false, true, KEY)) {
            gateway.reply.set(FakeUpstream.Reply.json(200, "{}"));
            gateway.send(CHAT, CALLER, BODY);
            gateway.send(CHAT, CALLER, BODY);
            var called = store.rows.getFirst();
            var cached = store.rows.getLast();
            assertThat(called.usageMissing()).isTrue();
            assertThat(called.cost()).isNull();
            assertThat(called.tokens()).isEqualTo(UsageRecord.Tokens.MISSING);
            assertThat(cached.usageMissing()).isTrue();
            assertThat(cached.cost()).isEqualTo(new BigDecimal("0.00000000"));
            assertThat(cached.savedCost()).isNull();

            gateway.reply.set(FakeUpstream.Reply.json(200, OK));
            String unknown = BODY.replace("qwen/primary", "qwen/unpriced");
            gateway.send(CHAT, CALLER, unknown);
            gateway.send(CHAT, CALLER, unknown);
            assertThat(store.rows.getLast().priceMissing()).isTrue();
            assertThat(store.rows.getLast().cost()).isEqualTo(new BigDecimal("0.00000000"));
            assertThat(store.rows.getLast().savedCost()).isNull();
        }
    }

    @ParameterizedTest
    @CsvSource(value = {
        "{'prompt_tokens':2,'total_tokens':2}|2||2",
        "{'completion_tokens':3}||3|3",
        "{'prompt_tokens':2,'completion_tokens':3}|2|3|5",
        "{'prompt_tokens':2,'completion_tokens':3,'total_tokens':7}|2|3|7",
        "{'prompt_tokens':2,'total_tokens':3}|||",
        "{'prompt_tokens':-1,'total_tokens':3}|||",
        "{'prompt_tokens':1.5}|||",
        "{'prompt_tokens':'3'}|||",
        "{'prompt_tokens':null}|||",
        "{'prompt_tokens':9223372036854775807,'completion_tokens':1}|||",
        "{}|||"
    }, delimiter = '|', quoteCharacter = '~')
    void validatesPartialUsage(String json, Long prompt, Long completion, Long total) {
        assertThat(UsageRecord.Tokens.parse(FakeUpstream.JSON.readTree(json.replace('\'', '"'))))
                .isEqualTo(new UsageRecord.Tokens(prompt, completion, total));
    }

    @Test
    void storesUpstreamErrorsAndSkipsAdmissionRejections() throws Exception {
        var store = new MemoryStore();
        try (var gateway = new Gateway(store::insert, true, false, KEY)) {
            assertThat(gateway.send(CHAT, null, BODY).getStatus()).isEqualTo(401);
            assertThat(gateway.send(CHAT, CALLER, "{}").getStatus()).isEqualTo(400);
            assertThat(gateway.send(CHAT, CALLER, "x".repeat(4096)).getStatus()).isEqualTo(413);
            gateway.reply.set(FakeUpstream.Reply.json(400, OK));
            assertThat(gateway.send(CHAT, CALLER, BODY).getContentAsString()).isEqualTo(OK);
            gateway.reply.set(FakeUpstream.Reply.json(429, OK));
            assertThat(gateway.send("/v1/reranks", CALLER, "{\"model\":\"qwen/rank\"}").getStatus()).isEqualTo(429);
            assertThat(gateway.send(CHAT, CALLER, BODY).getStatus()).isEqualTo(429);
            gateway.reply.set(FakeUpstream.Reply.json(200, "x".repeat(4096)));
            assertThat(gateway.send("/v1/reranks", "risk-agent", "{\"model\":\"qwen/rank\"}").getStatus()).isEqualTo(502);
        }
        try (var gateway = new Gateway(store::insert, false, false, "")) {
            assertThat(gateway.send("/v1/reranks", CALLER, "{\"model\":\"qwen/rank\"}").getStatus()).isEqualTo(503);
        }
        assertThat(store.rows).extracting(UsageRecord::status).containsExactly(400, 429, 502, 503);
        assertThat(store.rows).allSatisfy(row -> {
            assertThat(row.cost()).isEqualTo(new BigDecimal("0.00000000"));
            assertThat(row.tokens()).isEqualTo(UsageRecord.Tokens.ZERO);
            assertThat(row.usageMissing()).isFalse();
        });
        assertThat(store.rows.getLast().served()).isNull();
        assertThat(store.rows.getLast().currency()).isNull();
    }

    @Test
    void doesNotReportMissingPriceForFailedRequests(CapturedOutput output) throws Exception {
        var store = new MemoryStore();
        try (var gateway = new Gateway(store::insert, false, false, KEY)) {
            gateway.reply.set(FakeUpstream.Reply.json(400, "{}"));
            assertThat(gateway.send(CHAT, CALLER, BODY.replace("qwen/primary", "qwen/unpriced")).getStatus())
                    .isEqualTo(400);
        }
        assertThat(store.rows).hasSize(1);
        var row = store.rows.getFirst();
        assertThat(row.served()).isEqualTo(ModelTarget.parse("qwen/unpriced"));
        assertThat(row.cost()).isEqualByComparingTo("0");
        assertThat(row.priceMissing()).isFalse();
        assertThat(output.getAll()).doesNotContain("event=\"price_missing\"");
    }

    @Test
    void responseIsIntactWhileMysqlFailsAndTheRowIsWrittenLater(@TempDir Path directory, CapturedOutput output)
            throws Exception {
        var available = new AtomicBoolean();
        var store = new MemoryStore() {
            @Override
            public void insert(UsageRecord row) {
                if (!available.get()) {
                    throw new IllegalStateException("synthetic-secret-error-message");
                }
                super.insert(row);
            }
        };
        try (var spool = new UsageSpool(directory, 100_000);
                var writer = new UsageWriter(store, spool, 1, UsageWriterTest.FAST, new SimpleMeterRegistry());
                var gateway = new Gateway(writer::write, false, false, KEY)) {
            var response = gateway.send(CHAT, CALLER, BODY);
            assertThat(response.getStatus()).isEqualTo(200);
            assertThat(response.getContentAsString()).isEqualTo(OK);
            await().untilAsserted(() -> assertThat(spool.rows()).isEqualTo(1));
            try (var files = Files.list(directory)) {
                for (Path file : files.toList()) {
                    assertThat(Files.readString(file)).doesNotContain(PROMPT, KEY, "synthetic-private-answer");
                }
            }
            available.set(true);
            await().untilAsserted(() -> assertThat(spool.rows()).isZero());
        }
        assertThat(store.rows).singleElement().satisfies(row -> {
            assertThat(row.cost()).isEqualTo(new BigDecimal("0.00120000"));
            assertThat(row.usageDate()).isEqualTo(LocalDate.of(2026, 12, 11));
        });
        assertThat(output.getAll()).contains("event=\"usage_record_failed\"", "exception=\"IllegalStateException\"",
                "event=\"usage_store_recovered\"").doesNotContain("synthetic-secret-error-message", "usage_dropped");
    }

    private static BillingSettings.Price price(String model, String currency, String input, String output) {
        return new BillingSettings.Price(model, currency, new BigDecimal(input), new BigDecimal(output));
    }

    private static class MemoryStore implements UsageStore {
        final List<UsageRecord> rows = new ArrayList<>();

        @Override
        public void insert(UsageRecord row) {
            rows.add(row);
        }

        @Override
        public List<OperationsController.CacheItem> summarizeCache(LocalDate from, LocalDate to) {
            throw new UnsupportedOperationException();
        }

        @Override
        public List<Summary> summarize(LocalDate from, LocalDate to, String callerId) {
            throw new UnsupportedOperationException();
        }
    }

    private static final class TestClock extends Clock {
        private final AtomicReference<Instant> instant =
                new AtomicReference<>(Instant.parse("2026-12-11T00:00:00.123456Z"));

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return Clock.fixed(instant(), zone);
        }

        @Override
        public Instant instant() {
            return instant.get();
        }
    }

    private static final class Gateway implements AutoCloseable {
        private final AtomicReference<FakeUpstream.Reply> reply = new AtomicReference<>(FakeUpstream.Reply.json(200, OK));
        private final FakeUpstream primary = new FakeUpstream(request -> reply.get());
        private final FakeUpstream backup = new FakeUpstream(request -> FakeUpstream.Reply.json(200, OK));
        private final TestClock clock = new TestClock();
        private final ProxyService service;
        private final MockMvc mvc;

        Gateway(Consumer<UsageRecord> writer, boolean rateLimit, boolean caching, String key) {
            var qwen = new GatewayProperties.Provider(primary.url("/v1"), primary.url("/v1"), key);
            var deepseek = new GatewayProperties.Provider(backup.url("/v1"), null, KEY);
            var route = new GatewayProperties.Route(null, "qwen/*", null, List.of("deepseek/backup"));
            var properties = new GatewayProperties(Duration.ofSeconds(1), Duration.ofSeconds(2),
                    DataSize.ofKilobytes(2), DataSize.ofKilobytes(2), qwen, deepseek, null, true, List.of(route),
                    new GatewayProperties.CircuitBreakerSettings(20, 10, 50, Duration.ofSeconds(30), 3));
            service = new ProxyService(properties);
            var limitSettings = new RateLimitSettings(rateLimit, "billing", new RateLimitSettings.Limits(2, 10000), Map.of());
            var limits = new CallerRateLimits(limitSettings, new CallerRateLimiter() {
                private final Map<String, Long> requests = new HashMap<>();

                @Override
                public Counters check(String requestKey, String tokenKey, int tokenLimit) {
                    return new Counters(requests.merge(requestKey, 1L, Long::sum), 0);
                }

                @Override
                public void charge(String tokenKey, long tokens) {
                    // Admission tests exercise RPM only.
                }
            }, clock);
            var caches = caching ? new ResponseCaches(new CacheSettings(true, "billing", Duration.ofMinutes(1),
                    Duration.ofMinutes(1), DataSize.ofKilobytes(1)), new MemoryResponseCache(clock), clock)
                    : MemoryResponseCache.disabled();
            var billing = new BillingUsage(new BillingSettings(true, 1, null, Set.of(), PRICES), writer, clock);
            mvc = MockMvcBuilders.standaloneSetup(
                    new ProxyController(service, FakeUpstream.JSON, properties, limits, caches,
                            new PromptRedactor(FakeUpstream.JSON, true, PromptRedactor.DEFAULT_TYPES),
                            Optional.of(billing))).build();
        }

        MockHttpServletResponse send(String path, String caller, String body) throws Exception {
            var request = post(path).contentType("application/json").content(body);
            if (caller != null) {
                request.header("X-Caller-Id", caller);
            }
            return mvc.perform(request).andReturn().getResponse();
        }

        @Override
        public void close() {
            service.closeTransport();
            primary.close();
            backup.close();
        }
    }
}
