package io.github.yitingzhiqi.trustscf.llmgateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.UUID;
import org.apache.ibatis.session.SqlSessionFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.convention.TestBean;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;
import tools.jackson.databind.JsonNode;

@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
    "trustscf.llm-gateway.billing.enabled=true",
    "trustscf.llm-gateway.billing.admin-callers=ops,reporting",
    "trustscf.llm-gateway.rate-limit.enabled=false",
    "trustscf.llm-gateway.cache.enabled=true",
    "trustscf.llm-gateway.billing.prices[0].model=qwen/test",
    "trustscf.llm-gateway.billing.prices[0].currency=CNY",
    "trustscf.llm-gateway.billing.prices[0].input-per-million=0.8",
    "trustscf.llm-gateway.billing.prices[0].output-per-million=2"
})
@Import(LlmGatewayBillingMysqlIT.TestCache.class)
class LlmGatewayBillingMysqlIT {

    private static final String PROMPT = "synthetic-mysql-it-private-prompt";
    private static final String KEY = "synthetic-mysql-it-upstream-key";
    private static final String PASSWORD = "synthetic-mysql-it-password";
    private static final String ANSWER = "synthetic-mysql-it-private-answer";
    private static final LocalDate DATE = LocalDate.of(2026, 12, 11);
    private static final FakeUpstream UPSTREAM = new FakeUpstream(request -> FakeUpstream.Reply.json(200, """
            {"usage":{"prompt_tokens":1000,"completion_tokens":200,"total_tokens":1200},"answer":"%s"}
            """.formatted(ANSWER)));

    @Container
    static final MySQLContainer MYSQL = new MySQLContainer("mysql:8.4")
            .withDatabaseName("trustscf_llm_gateway").withUsername("trustscf_llm_gateway").withPassword(PASSWORD);

    @TempDir
    static Path spool;

    @TestBean(name = "rateLimitClock")
    Clock fixedGatewayClock;

    static Clock fixedGatewayClock() {
        return Clock.fixed(DATE.atStartOfDay().toInstant(ZoneOffset.UTC), ZoneOffset.UTC);
    }

    @LocalServerPort
    int port;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    UsageStore store;

    @Autowired
    SqlSessionFactory mybatis;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", MYSQL::getJdbcUrl);
        registry.add("spring.datasource.username", MYSQL::getUsername);
        registry.add("spring.datasource.password", MYSQL::getPassword);
        registry.add("trustscf.llm-gateway.billing.spool.directory", spool::toString);
        registry.add("trustscf.llm-gateway.qwen.base-url", () -> UPSTREAM.url("/v1"));
        registry.add("trustscf.llm-gateway.qwen.api-key", () -> KEY);
    }

    @AfterAll
    static void closeUpstream() {
        UPSTREAM.close();
    }

    @Test
    void flywayAndRealGroupedQueriesCoverWritesCachingAndIdempotency(CapturedOutput output) throws Exception {
        assertThat(jdbc.sql("SELECT CURRENT_USER()").query(String.class).single()).startsWith("trustscf_llm_gateway@");
        assertThat(jdbc.sql("SELECT COUNT(*) FROM flyway_schema_history WHERE version = '1' AND success = 1")
                .query(Long.class).single()).isEqualTo(1L);

        try (var client = HttpClient.newHttpClient()) {
            var request = HttpRequest.newBuilder(uri("/v1/chat/completions")).header("X-Caller-Id", "knowledge")
                    .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString("""
                            {"model":"qwen/test","temperature":0,"messages":[{"role":"user","content":"%s"}]}
                            """.formatted(PROMPT))).build();
            var first = client.send(request, HttpResponse.BodyHandlers.ofString());
            var second = client.send(request, HttpResponse.BodyHandlers.ofString());
            assertThat(first.statusCode()).isEqualTo(200);
            assertThat(second.statusCode()).isEqualTo(200);
            assertThat(first.headers().firstValue("X-Gateway-Cache")).contains("miss");
            assertThat(second.headers().firstValue("X-Gateway-Cache")).contains("hit");
            assertThat(UPSTREAM.requests()).hasSize(1);

            await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                    assertThat(jdbc.sql("SELECT COUNT(*) FROM llm_usage_record").query(Long.class).single()).isEqualTo(2L));
            var rows = jdbc.sql("SELECT * FROM llm_usage_record ORDER BY attempts DESC").query().listOfRows();
            assertThat(rows.getFirst()).containsEntry("cost", new BigDecimal("0.00120000"))
                    .containsEntry("input_price", new BigDecimal("0.800000"))
                    .containsEntry("output_price", new BigDecimal("2.000000")).containsEntry("currency", "CNY");
            assertThat(rows.getLast()).containsEntry("cost", new BigDecimal("0.00000000"))
                    .containsEntry("saved_cost", new BigDecimal("0.00120000")).containsEntry("cache", "hit")
                    .containsEntry("total_tokens", 1200L);
            assertThat(rows.toString()).doesNotContain(PROMPT, KEY, PASSWORD, ANSWER);

            var usage = client.send(HttpRequest.newBuilder(uri("/v1/usage?from=2026-12-10&to=2026-12-11"))
                    .header("X-Caller-Id", "knowledge").build(), HttpResponse.BodyHandlers.ofString());
            assertThat(usage.statusCode()).isEqualTo(200);
            var result = FakeUpstream.JSON.readTree(usage.body());
            assertThat(result.path("items").size()).isEqualTo(1);
            assertThat(result.at("/items/0/requests").longValue()).isEqualTo(2);
            assertThat(result.at("/items/0/cacheHits").longValue()).isEqualTo(1);
            assertThat(result.at("/items/0/totalTokens").longValue()).isEqualTo(2400);
            assertThat(result.at("/totals/0/cost").stringValue()).isEqualTo("0.00120000");
            assertThat(result.at("/totals/0/savedCost").stringValue()).isEqualTo("0.00120000");

            addOtherGroups();
            var requestAll = HttpRequest.newBuilder(uri("/v1/usage?from=2026-12-10&to=2026-12-11"))
                    .header("X-Caller-Id", "reporting").build();
            var all = client.send(requestAll, HttpResponse.BodyHandlers.ofString());
            assertThat(all.statusCode()).isEqualTo(200);
            var summary = FakeUpstream.JSON.readTree(all.body());
            assertThat(summary.path("items").size()).isEqualTo(5);
            assertThat(summary.path("totals").size()).isEqualTo(2);
            assertThat(summary.at("/items/0/date").stringValue()).isEqualTo("2026-12-10");
            assertThat(summary.at("/items/0/model").stringValue()).isEqualTo("gpt-test");
            assertThat(summary.at("/items/0/cost").isNull()).isTrue();
            assertThat(summary.at("/items/0/usageMissingRequests").longValue()).isEqualTo(1);
            assertThat(summary.at("/items/4/provider").isNull()).isTrue();
            assertThat(summary.at("/items/4/failures").longValue()).isEqualTo(1);
            assertThat(summary.at("/totals/0/currency").stringValue()).isEqualTo("CNY");
            assertThat(summary.at("/totals/1/currency").stringValue()).isEqualTo("USD");
            assertThat(summary.at("/totals/1/cost").isNull()).isTrue();
            assertThat(jdbc.sql("SELECT COUNT(*) FROM llm_usage_record").query(Long.class).single()).isEqualTo(6L);

            operatorReports(client);
        }
        var statement = mybatis.getConfiguration().getMappedStatement(UsageMapper.class.getName() + ".summarize");
        assertThat(statement.getBoundSql(Map.of("from", DATE, "to", DATE, "callerId", "knowledge")).getSql())
                .contains("GROUP BY usage_date, caller_id, served_provider, served_model, currency");
        assertThat(output.getAll()).contains("\"currency\":\"CNY\"", "\"priceMissing\":false")
                .doesNotContain(PROMPT, KEY, PASSWORD, ANSWER);
    }

    /** The admin page's two reports (T621) over the same rows, plus one row per cache outcome. */
    private void operatorReports(HttpClient client) throws Exception {
        var target = ModelTarget.parse("qwen/test");
        for (String cache : new String[]{"too_large", "skip", "bypass", "unavailable", "disabled",
            "semantic_hit", "semantic_check"}) {
            store.insert(new UsageRecord(UUID.randomUUID().toString(), DATE.atStartOfDay(), DATE, "knowledge", "chat",
                    target, target, 200, cache, 1, new UsageRecord.Tokens(7L, 0L, 7L), false, "CNY", BigDecimal.ONE,
                    BigDecimal.ONE, BigDecimal.ZERO, null, false, 2));
        }
        var usage = operatorGet(client, "usage?from=2026-12-10&to=2026-12-11");
        assertThat(usage.path("callerId").isNull()).isTrue();
        assertThat(usage.path("items").size()).isEqualTo(5);
        assertThat(usage.at("/totals/0/savedCost").stringValue()).isEqualTo("0.00120000");

        var items = operatorGet(client, "cache?from=2026-12-11&to=2026-12-11").path("items");
        assertThat(items.size()).isEqualTo(3); // knowledge, Knowledge and risk-agent on the requested model
        var knowledge = items.valueStream().filter(i -> i.path("callerId").stringValue().equals("knowledge"))
                .findFirst().orElseThrow();
        assertThat(knowledge.path("model").stringValue()).isEqualTo("test");
        assertThat(knowledge.path("requests").longValue()).isEqualTo(8); // semantic_check is not a request
        assertThat(knowledge.path("hits").longValue()).isEqualTo(2);
        assertThat(knowledge.path("semanticHits").longValue()).isEqualTo(1);
        assertThat(knowledge.path("misses").longValue()).isEqualTo(2);
        for (String field : new String[]{"skipped", "bypassed", "unavailable", "disabled"}) {
            assertThat(knowledge.path(field).longValue()).as(field).isEqualTo(1);
        }
        assertThat(knowledge.path("savedTokens").longValue()).isEqualTo(1207);
        assertThat(operatorGet(client, "cache?from=2026-12-01&to=2026-12-02").path("items").size()).isZero();
    }

    private JsonNode operatorGet(HttpClient client, String path) throws Exception {
        var response = client.send(HttpRequest.newBuilder(uri("/api/llm-gateway/ops/" + path))
                .header("X-Caller-Id", "ops-001").header("X-Caller-Roles", "OPERATOR").build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return FakeUpstream.JSON.readTree(response.body());
    }

    private void addOtherGroups() {
        var target = ModelTarget.parse("openai/gpt-test");
        var prior = DATE.minusDays(1);
        var row = new UsageRecord(UUID.randomUUID().toString(), prior.atStartOfDay(), prior, "risk-agent",
                "chat", target, target, 200, "miss", 1, UsageRecord.Tokens.MISSING, true, "USD",
                BigDecimal.valueOf(5), BigDecimal.valueOf(30), null, null, false, 123);
        store.insert(row);
        store.insert(row);
        var requested = ModelTarget.parse("qwen/test");
        for (String model : new String[]{"test", "Test"}) {
            store.insert(new UsageRecord(UUID.randomUUID().toString(), DATE.atStartOfDay(), DATE, "Knowledge",
                    "chat", requested, new ModelTarget("qwen", model), 200, "miss", 1, UsageRecord.Tokens.ZERO,
                    false, "CNY", BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ZERO, null, false, 2));
        }
        store.insert(new UsageRecord(UUID.randomUUID().toString(), DATE.atStartOfDay(), DATE, "risk-agent",
                "chat", requested, null, 503, "miss", 0, UsageRecord.Tokens.ZERO, false,
                null, null, null, BigDecimal.ZERO, null, false, 2));
    }

    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + port + path);
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class TestCache {

        @Bean
        @Primary
        ResponseCache memoryCache() {
            return new MemoryResponseCache(Clock.systemUTC());
        }
    }
}
