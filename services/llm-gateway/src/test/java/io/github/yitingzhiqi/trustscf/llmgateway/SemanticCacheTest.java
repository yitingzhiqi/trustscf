package io.github.yitingzhiqi.trustscf.llmgateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.util.unit.DataSize;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/** ADR-0049: the fake vendor embeds, judges and answers; its verdicts and vectors are set per test. */
class SemanticCacheTest {

    private static final String CHAT = "/v1/chat/completions";
    private static final String CACHE = "X-Gateway-Cache";
    private static final String PASSAGES = "<资料 编号=\"1\">\n逾期按日万分之五计收罚息。\n</资料>\n\n";
    private static final String FIRST = "逾期还款的罚息怎么算？";
    private static final String REWORDED = "还款逾期后罚息如何计算？";
    private static final float[] ALIKE = {1, 0.1f};

    private final RateLimitTestClock clock = new RateLimitTestClock();
    private final MemoryResponseCache memory = new MemoryResponseCache(clock);
    private final MemorySemanticIndex index = new MemorySemanticIndex();
    private final List<UsageRecord> rows = Collections.synchronizedList(new ArrayList<>());
    private final Map<String, Long> charged = new HashMap<>();
    private final Map<String, float[]> vectors = new HashMap<>();
    private final ExecutorService writes = Executors.newSingleThreadExecutor();
    private final List<AutoCloseable> resources = new ArrayList<>();
    private String verdict = "SAME";
    private int helperStatus = 200;
    private int helperDelay;
    private int chatStatus = 200;
    private final FakeUpstream vendor = new FakeUpstream(this::answer);
    private final MockMvc mvc = gateway(index, settings(Set.of("knowledge"), 0.8));

    private FakeUpstream.Reply answer(FakeUpstream.Request request) {
        JsonNode body = request.body();
        if (request.path().endsWith("/embeddings")) {
            float[] v = vectors.getOrDefault(body.at("/input/0").stringValue(), ALIKE);
            return helper("""
                    {"data":[{"embedding":[%s,%s]}],"usage":{"prompt_tokens":7,"total_tokens":7}}"""
                    .formatted(v[0], v[1]));
        }
        if (body.path("model").stringValue().equals("judge")) {
            return helper("""
                    {"choices":[{"message":{"content":"%s"}}],"usage":{"prompt_tokens":100,"completion_tokens":1,\
                    "total_tokens":101}}""".formatted(verdict));
        }
        return FakeUpstream.Reply.json(chatStatus, """
                {"choices":[{"index":0,"message":{"role":"assistant","content":"answer %d"},"finish_reason":"stop"}],\
                "usage":{"prompt_tokens":900,"completion_tokens":100,"total_tokens":1000}}""".formatted(answers()));
    }

    private FakeUpstream.Reply helper(String body) {
        return new FakeUpstream.Reply(helperStatus, "application/json", null, body, helperDelay);
    }

    private long calls(String kind) {
        return vendor.requests().stream().filter(r -> switch (kind) {
            case "embed" -> r.path().endsWith("/embeddings");
            case "judge" -> r.body().path("model").stringValue().equals("judge");
            default -> r.body().path("model").stringValue().equals("chat");
        }).count();
    }

    private long answers() {
        return calls("chat");
    }

    private static SemanticSettings settings(Set<String> callers, double minSimilarity) {
        return new SemanticSettings(callers, "qwen/embed", "qwen/judge", minSimilarity, Duration.ofMillis(500), 200,
                60, "问题");
    }

    private MockMvc gateway(SemanticIndex semanticIndex, SemanticSettings settings) {
        var provider = new GatewayProperties.Provider(vendor.url("/v1"), vendor.url("/v1"), "key");
        var properties = new GatewayProperties(Duration.ofSeconds(1), Duration.ofSeconds(5), DataSize.ofKilobytes(64),
                DataSize.ofKilobytes(64), provider, provider, null, true,
                List.of(new GatewayProperties.Route(List.of(), "qwen/*", null, List.of("deepseek/chat"))),
                new GatewayProperties.CircuitBreakerSettings(20, 10, 50, Duration.ofSeconds(30), 3));
        var limits = new CallerRateLimits(new RateLimitSettings(true, "test",
                new RateLimitSettings.Limits(100, 1_000_000), Map.of()), new CallerRateLimiter() {
                    @Override
                    public Counters check(String requestKey, String tokenKey, int tokenLimit) {
                        return new Counters(1, 0);
                    }

                    @Override
                    public synchronized void charge(String tokenKey, long tokens) {
                        charged.merge("tokens", tokens, Long::sum);
                    }
                }, clock);
        var cacheSettings = new CacheSettings(true, "test", Duration.ofMinutes(10), Duration.ofMinutes(10),
                DataSize.ofKilobytes(64));
        var caches = new ResponseCaches(cacheSettings, memory, clock);
        var billing = new BillingUsage(new BillingSettings(true, 10, null, Set.of(), List.of(
                new BillingSettings.Price("qwen/chat", "CNY", BigDecimal.ONE, BigDecimal.ONE),
                new BillingSettings.Price("qwen/embed", "CNY", BigDecimal.ONE, BigDecimal.ZERO),
                new BillingSettings.Price("qwen/judge", "CNY", BigDecimal.ONE, BigDecimal.ONE))), rows::add, clock);
        var models = ProxyService.forSemanticCache(properties, settings.timeout(), null,
                io.micrometer.tracing.Tracer.NOOP);
        var service = new ProxyService(properties);
        resources.add(models::closeTransport);
        resources.add(service::closeTransport);
        return MockMvcBuilders.standaloneSetup(new ProxyController(service, FakeUpstream.JSON, properties, limits,
                caches, new PromptRedactor(FakeUpstream.JSON, true, PromptRedactor.DEFAULT_TYPES), Optional.of(billing),
                new SemanticCache(settings, cacheSettings, caches, semanticIndex, models, limits, billing, writes)))
                .build();
    }

    @AfterEach
    void close() throws Exception {
        writes.shutdownNow();
        for (var resource : resources) {
            resource.close();
        }
        vendor.close();
    }

    private static ObjectNode ask(String context, String question) {
        ObjectNode body = FakeUpstream.JSON.createObjectNode().put("model", "qwen/chat").put("temperature", 0);
        var messages = body.putArray("messages");
        messages.addObject().put("role", "system").put("content", "只依据资料回答。");
        messages.addObject().put("role", "user").put("content", context + "<问题>\n" + question + "\n</问题>");
        return body;
    }

    private MockHttpServletResponse send(JsonNode body) throws Exception {
        return send(mvc, "knowledge", body);
    }

    private MockHttpServletResponse send(MockMvc gateway, String caller, JsonNode body, String... headers)
            throws Exception {
        var request = post(CHAT).contentType("application/json").content(body.toString()).header("X-Caller-Id", caller);
        for (int i = 0; i < headers.length; i += 2) {
            request.header(headers[i], headers[i + 1]);
        }
        var response = gateway.perform(request).andReturn().getResponse();
        writes.submit(() -> { }).get();
        return response;
    }

    private static String text(MockHttpServletResponse response) {
        return FakeUpstream.JSON.readTree(response.getContentAsByteArray())
                .at("/choices/0/message/content").stringValue();
    }

    @Test
    void sameQuestionInOtherWordsReusesTheAnswer() throws Exception {
        assertThat(send(ask(PASSAGES, FIRST)).getHeader(CACHE)).isEqualTo("miss");
        assertThat(calls("judge")).isZero();

        var hit = send(ask(PASSAGES, REWORDED));
        assertThat(hit.getHeader(CACHE)).isEqualTo("semantic_hit");
        assertThat(hit.getHeader("X-Gateway-Attempts")).isEqualTo("0");
        assertThat(hit.getHeader("X-Gateway-Served-Model")).isEqualTo("qwen/chat");
        assertThat(text(hit)).isEqualTo("answer 1");
        assertThat(answers()).isEqualTo(1);

        // The judge sees the two questions as data and nothing of the passages.
        var judged = vendor.requests().getLast().body();
        assertThat(judged.at("/messages/1/content").stringValue()).contains(FIRST, REWORDED).doesNotContain("万分之五");
        assertThat(judged.path("temperature").intValue()).isZero();
        assertThat(judged.path("enable_thinking").booleanValue()).isFalse();
        // The same words again are an exact hit and cost nothing.
        assertThat(send(ask(PASSAGES, FIRST)).getHeader(CACHE)).isEqualTo("hit");
        assertThat(calls("embed")).isEqualTo(2);
    }

    @Test
    void deepSeekCanJudge() throws Exception {
        var gateway = gateway(index, new SemanticSettings(Set.of("knowledge"), "qwen/embed", "deepseek/judge", 0.8,
                Duration.ofMillis(500), 200, 60, "问题"));
        send(gateway, "knowledge", ask(PASSAGES, FIRST));
        assertThat(send(gateway, "knowledge", ask(PASSAGES, REWORDED)).getHeader(CACHE)).isEqualTo("semantic_hit");
        assertThat(vendor.requests().getLast().body().at("/thinking/type").stringValue()).isEqualTo("disabled");
    }

    @Test
    void extraCallsAreBilledAndChargedAndTheHitCountsAsSaved() throws Exception {
        send(ask(PASSAGES, FIRST));
        send(ask(PASSAGES, REWORDED));
        assertThat(rows).extracting(UsageRecord::cache)
                .containsExactlyInAnyOrder("miss", "semantic_check", "semantic_check", "semantic_check", "semantic_hit");
        assertThat(rows).filteredOn(r -> r.cache().equals("semantic_check"))
                .extracting(r -> r.served().model() + " " + r.cost().stripTrailingZeros().toPlainString())
                .containsExactly("embed 0.000007", "embed 0.000007", "judge 0.000101");
        var hit = rows.getLast();
        assertThat(hit.cost()).isEqualByComparingTo("0");
        assertThat(hit.savedCost()).isEqualByComparingTo("0.001");
        assertThat(charged).containsEntry("tokens", 1000L + 7 + 7 + 101);
    }

    @ParameterizedTest
    @ValueSource(strings = {"DIFFERENT", "", "SAME or DIFFERENT", "The same", "same"})
    void anythingButAClearYesIsAMiss(String answer) throws Exception {
        verdict = answer;
        send(ask(PASSAGES, FIRST));
        var other = send(ask(PASSAGES, REWORDED));
        assertThat(other.getHeader(CACHE)).isEqualTo("miss");
        assertThat(text(other)).isEqualTo("answer 2");
    }

    @ParameterizedTest
    @CsvSource({
        "超温 30 分钟要上报吗？,超温 60 分钟要上报吗？",
        "合同 HT-2026-001 的金额？,合同 HT-2026-002 的金额？",
        "2025 年的利率？,利率？"})
    void differentNumbersNeverReachTheJudge(String first, String second) throws Exception {
        send(ask(PASSAGES, first));
        assertThat(send(ask(PASSAGES, second)).getHeader(CACHE)).isEqualTo("miss");
        assertThat(calls("judge")).isZero();
    }

    @Test
    void literalsIgnoreWidthCaseAndOrder() {
        assertThat(SemanticCache.literals("合同ＨＴ-2026-001，３０天，1.5%")).containsExactly("1.5", "30", "ht-2026-001")
                .isEqualTo(SemanticCache.literals("1.5% 与 30 天：ht-2026-001"));
        assertThat(SemanticCache.literals("罚息怎么算？")).isEmpty();
    }

    @Test
    void dissimilarQuestionIsNotJudged() throws Exception {
        vectors.put(REWORDED, new float[]{0, 1});
        send(ask(PASSAGES, FIRST));
        assertThat(send(ask(PASSAGES, REWORDED)).getHeader(CACHE)).isEqualTo("miss");
        assertThat(calls("judge")).isZero();
    }

    @Test
    void anyOtherDifferenceIsAnotherContext() throws Exception {
        send(ask(PASSAGES, FIRST));
        var otherPassages = ask(PASSAGES.replace("万分之五", "万分之六"), REWORDED);
        var otherModel = ask(PASSAGES, REWORDED).put("model", "deepseek/chat");
        var otherLimit = ask(PASSAGES, REWORDED).put("max_tokens", 10);
        var otherSystem = ask(PASSAGES, REWORDED);
        ((ObjectNode) otherSystem.at("/messages/0")).put("content", "用英文回答。");
        var untagged = ask(PASSAGES, REWORDED);
        ((ObjectNode) untagged.at("/messages/1")).put("content", REWORDED);
        for (var body : List.of(otherPassages, otherModel, otherLimit, otherSystem, untagged)) {
            assertThat(send(body).getHeader(CACHE)).as(body.toString()).isEqualTo("miss");
        }
        assertThat(calls("judge")).isZero();
        assertThat(index.scopes).hasSize(6);
    }

    @Test
    void callersDoNotShareAndOnlyListedOnesTakePart() throws Exception {
        var both = gateway(index, settings(Set.of("knowledge", "other"), 0.8));
        send(both, "knowledge", ask(PASSAGES, FIRST));
        assertThat(send(both, "other", ask(PASSAGES, REWORDED)).getHeader(CACHE)).isEqualTo("miss");
        long before = calls("embed");
        for (String question : List.of(FIRST, REWORDED)) {
            assertThat(send(both, "risk-agent", ask(PASSAGES, question)).getHeader(CACHE)).isEqualTo("miss");
        }
        assertThat(calls("embed")).isEqualTo(before);
        assertThat(calls("judge")).isZero();
    }

    @Test
    void requestsThatDoNotQualifyCostNoExtraCall() throws Exception {
        var tools = ask(PASSAGES, FIRST);
        tools.putArray("tools");
        var sampled = ask(PASSAGES, FIRST).put("temperature", 0.7);
        var personal = ask(PASSAGES, "13900000001 是谁的电话？");
        var tooLong = ask(PASSAGES, "长".repeat(61));
        var blank = ask(PASSAGES, " ");
        var toolResult = ask(PASSAGES, FIRST);
        ((ObjectNode) toolResult.at("/messages/1")).put("role", "assistant");
        var parts = ask(PASSAGES, FIRST);
        ((ObjectNode) parts.at("/messages/1")).putArray("content").addObject().put("type", "text").put("text", FIRST);
        var noMessages = FakeUpstream.JSON.createObjectNode().put("model", "qwen/chat").put("temperature", 0);
        for (var body : List.of(tools, sampled, personal, tooLong, blank, toolResult, parts, noMessages)) {
            assertThat(send(body).getStatus()).as(body.toString()).isEqualTo(200);
        }
        send(mvc, "knowledge", ask(PASSAGES, REWORDED), "Cache-Control", "no-cache");
        assertThat(calls("embed")).isZero();
        assertThat(index.scopes).isEmpty();
    }

    @Test
    void answersOfAStandInAreNotRemembered() throws Exception {
        chatStatus = 503;
        assertThat(send(ask(PASSAGES, FIRST)).getStatus()).isEqualTo(503);
        assertThat(calls("embed")).isZero();
        assertThat(index.scopes).isEmpty();
    }

    @Test
    void anExpiredAnswerIsNotReusedAndLeavesTheIndex() throws Exception {
        clock.set("2026-12-23T00:00:00Z");
        send(ask(PASSAGES, FIRST));
        String expired = index.scopes.values().iterator().next().keySet().iterator().next();
        clock.set("2026-12-23T00:10:00Z");
        assertThat(send(ask(PASSAGES, REWORDED)).getHeader(CACHE)).isEqualTo("miss");
        assertThat(calls("judge")).isZero();
        assertThat(index.scopes.values().iterator().next()).hasSize(1).doesNotContainKey(expired);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void failingOrSlowModelCallsAreAMiss(boolean slow) throws Exception {
        send(ask(PASSAGES, FIRST));
        if (slow) {
            helperDelay = 1500;
        } else {
            helperStatus = 500;
        }
        long start = System.nanoTime();
        var response = send(ask(PASSAGES, REWORDED));
        assertThat(response.getHeader(CACHE)).isEqualTo("miss");
        assertThat(text(response)).isEqualTo("answer 2");
        // One timeout before the answer, one more in the background afterwards.
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(4));
        assertThat(calls("judge")).isZero();
        assertThat(rows).filteredOn(r -> r.status() == (slow ? 504 : 500)).isNotEmpty()
                .allSatisfy(r -> assertThat(r.cache()).isEqualTo("semantic_check"));
    }

    @Test
    void indexFailuresAreAMiss() throws Exception {
        var failing = new SemanticIndex() {
            @Override
            public boolean exists(String scope) {
                throw new DataAccessResourceFailureException("down");
            }

            @Override
            public List<Candidate> nearest(String scope, float[] vector, int count) {
                throw new AssertionError();
            }

            @Override
            public void add(String scope, float[] vector, String answerKey, String question, int maxEntries,
                    Duration ttl) {
                throw new DataAccessResourceFailureException("down");
            }

            @Override
            public void remove(String scope, String answerKey) {
                throw new AssertionError();
            }
        };
        var gateway = gateway(failing, settings(Set.of("knowledge"), 0.8));
        for (String question : List.of(FIRST, REWORDED)) {
            var response = send(gateway, "knowledge", ask(PASSAGES, question));
            assertThat(response.getStatus()).isEqualTo(200);
            assertThat(response.getHeader(CACHE)).isEqualTo("miss");
        }
    }

    @Test
    void streamedAndWholeAnswersShareTheContext() throws Exception {
        send(ask(PASSAGES, FIRST));
        var streamed = send(ask(PASSAGES, REWORDED).put("stream", true));
        assertThat(streamed.getHeader(CACHE)).isEqualTo("semantic_hit");
        assertThat(streamed.getContentAsString()).contains("answer 1", "data: [DONE]");
    }

    @Test
    void aClosingTagInsideAPassageDoesNotMoveTheQuestion() throws Exception {
        String nested = PASSAGES + "<问题>\n甲\n</问题>\n";
        send(ask(nested, FIRST));
        send(ask(nested, REWORDED));
        assertThat(vendor.requests().getLast().body().at("/messages/1/content").stringValue())
                .contains(FIRST, REWORDED).doesNotContain("甲");
    }

    @ParameterizedTest
    @CsvSource({"claude/x,qwen/j,0.8", "qwen/e,openai/j,0.8", "nonsense,qwen/j,0.8", "qwen/e,qwen/j,0",
        "qwen/e,qwen/j,1.1"})
    void rejectsInvalidSettings(String embedding, String judge, double similarity) {
        assertThatThrownBy(() -> new SemanticSettings(Set.of(), embedding, judge, similarity, Duration.ofSeconds(1), 1,
                1, "q")).isInstanceOf(IllegalArgumentException.class)
                .hasMessageStartingWith("trustscf.llm-gateway.cache.semantic.");
    }
}
