package io.github.yitingzhiqi.trustscf.llmgateway;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.ConsoleAppender;
import ch.qos.logback.core.read.ListAppender;
import io.github.yitingzhiqi.trustscf.common.web.RequestIdFilter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.boot.logging.logback.StructuredLogEncoder;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.core.env.Environment;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.util.unit.DataSize;

class UpstreamMetricsTest {

    private static final String PROVIDER_CREDENTIAL = "synthetic-credential";
    private static final String PROMPT = "synthetic-prompt-content";

    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();

    @AfterEach
    void closeRegistry() {
        meters.close();
    }

    @ParameterizedTest
    @CsvSource({"200,success", "302,success", "401,http_4xx", "429,http_429", "503,http_5xx"})
    void classifiesHttpRepliesWithoutChangingTheirStatus(int status, String outcome) {
        try (var upstream = new FakeUpstream(req -> FakeUpstream.Reply.json(status, "{}"))) {
            var proxy = new ProxyService(properties(upstream, false, PROVIDER_CREDENTIAL), meters);
            try {
                assertThat(send(proxy, "qwen").outcome().reply().status()).isEqualTo(status);
                assertCount(meters, "qwen", "chat", outcome, 1);
                assertThat(meters.get("llm.gateway.upstream.latency").tags("provider", "qwen", "endpoint", "chat")
                        .timer().count()).isEqualTo(1);
            } finally {
                proxy.closeTransport();
            }
        }
    }

    @Test
    void countsFallbackAndLogsFailureWithoutThePayloadOrCredential() {
        var logger = (Logger) LoggerFactory.getLogger(UpstreamMetrics.class);
        var appender = new ListAppender<ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        MDC.put("requestId", "obs-request-123");
        try (var upstream = new FakeUpstream(req -> FakeUpstream.Reply.json(
                    req.path().startsWith("/qwen") ? 503 : 200, "{\"synthetic_response\":true}"))) {
            var proxy = new ProxyService(properties(upstream, true, PROVIDER_CREDENTIAL), meters);
            try {
                assertThat(meters.find("llm.gateway.fallbacks").counters()).hasSize(6)
                        .allSatisfy(counter -> {
                            assertThat(counter.count()).isZero();
                            assertThat(counter.getId().getTag("from_provider")).isEqualTo("qwen");
                            assertThat(counter.getId().getTag("to_provider")).isEqualTo("deepseek");
                        });
                assertThat(send(proxy, "qwen").attempts()).isEqualTo(2);
                assertCount(meters, "qwen", "chat", "http_5xx", 1);
                assertCount(meters, "deepseek", "chat", "success", 1);
                assertThat(fallback(meters, "upstream_5xx")).isEqualTo(1);
                assertThat(appender.list).singleElement().satisfies(event -> {
                    Map<String, Object> fields = event.getKeyValuePairs().stream()
                            .collect(Collectors.toMap(pair -> pair.key, pair -> pair.value));
                    fields.putAll(event.getMDCPropertyMap());
                    assertThat(fields).containsAllEntriesOf(Map.of("event", "upstream_failure",
                            "requestId", "obs-request-123", "callerId", "obs-test", "provider", "qwen",
                            "model", "a", "endpoint", "chat", "outcome", "http_5xx", "status", 503,
                            "attempt", 1, "fallbackTo", "deepseek")).containsKey("latencyMs");
                    assertThat(event.getThrowableProxy()).isNull();
                    assertThat(event.getFormattedMessage() + fields).doesNotContain(PROMPT, PROVIDER_CREDENTIAL,
                            "synthetic_response", "messages");
                });
            } finally {
                proxy.closeTransport();
            }
        } finally {
            MDC.remove("requestId");
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void writesFailedAttemptAndMdcRequestIdAsOneLogstashJsonLine(CapturedOutput output) {
        var environment = new MockEnvironment().withProperty("logging.structured.format.console", "logstash");
        var logger = (Logger) LoggerFactory.getLogger(UpstreamMetrics.class);
        var loggingContext = new LoggerContext();
        loggingContext.putObject(Environment.class.getName(), environment);
        var encoder = new StructuredLogEncoder();
        encoder.setContext(loggingContext);
        encoder.setFormat(environment.getRequiredProperty("logging.structured.format.console"));
        encoder.start();
        var console = new ConsoleAppender<ILoggingEvent>();
        console.setContext(loggingContext);
        console.setEncoder(encoder);
        console.start();

        boolean additive = logger.isAdditive();
        logger.setAdditive(false);
        logger.addAppender(console);
        MDC.put(RequestIdFilter.MDC_KEY, "obs-request-123");
        try (var upstream = new FakeUpstream(req -> FakeUpstream.Reply.json(
                        req.path().startsWith("/qwen") ? 503 : 200, "{}"))) {
            var proxy = new ProxyService(properties(upstream, true, PROVIDER_CREDENTIAL), meters);
            try {
                assertThat(send(proxy, "qwen").attempts()).isEqualTo(2);
            } finally {
                proxy.closeTransport();
            }
        } finally {
            MDC.remove(RequestIdFilter.MDC_KEY);
            logger.detachAppender(console);
            logger.setAdditive(additive);
            console.stop();
            encoder.stop();
            loggingContext.stop();
        }

        var failures = output.getOut().lines().filter(line -> line.startsWith("{"))
                .map(FakeUpstream.JSON::readTree)
                .filter(line -> "upstream_failure".equals(line.path("event").asString()))
                .toList();
        assertThat(failures).singleElement().satisfies(line -> {
            assertThat(line.path("requestId").asString()).isEqualTo("obs-request-123");
            assertThat(line.path("status").asInt()).isEqualTo(503);
            assertThat(line.path("fallbackTo").asString()).isEqualTo("deepseek");
        });
    }

    @Test
    void missingProviderConfigurationOnlyCountsTheFallback() {
        try (var upstream = new FakeUpstream(req -> FakeUpstream.Reply.json(200, "{}"))) {
            var proxy = new ProxyService(properties(upstream, true, ""), meters);
            try {
                assertThat(send(proxy, "qwen").attempts()).isEqualTo(1);
                assertThat(meters.find("llm.gateway.upstream.requests").tag("provider", "qwen").counters()).isEmpty();
                assertCount(meters, "deepseek", "chat", "success", 1);
                assertThat(fallback(meters, "provider_unavailable")).isEqualTo(1);
            } finally {
                proxy.closeTransport();
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"qwen,2048,0,chat,io_error", "openai,2,0,responses,io_error", "qwen,2,2500,chat,timeout"})
    void classifiesReadFailuresAndResponsesConversionFailures(String provider, int length, int delay,
            String endpoint, String outcome) {
        try (var upstream = new FakeUpstream(req -> new FakeUpstream.Reply(200, "application/json", null,
                    provider.equals("openai") ? "[]" : length == 2 ? "{}" : " ".repeat(length), delay))) {
            var proxy = new ProxyService(properties(upstream, false, PROVIDER_CREDENTIAL), meters);
            try {
                assertThat(send(proxy, provider).outcome().error()).isNotNull();
                assertCount(meters, provider, endpoint, outcome, 1);
            } finally {
                proxy.closeTransport();
            }
        }
    }

    @Test
    void reportsClosedOpenAndHalfOpenAndCountsAShortCircuit() throws Exception {
        var upstreamCalls = new AtomicInteger();
        var halfOpen = new AtomicInteger(-1);
        try (var upstream = new FakeUpstream(req -> {
                    int call = upstreamCalls.incrementAndGet();
                    if (call == 3) {
                        halfOpen.set((int) state(meters));
                    }
                    return FakeUpstream.Reply.json(call == 3 ? 200 : 503, "{}");
                })) {
            var proxy = new ProxyService(properties(upstream, false, PROVIDER_CREDENTIAL), meters);
            try {
                send(proxy, "qwen");
                assertThat(state(meters)).isZero();
                send(proxy, "qwen");
                assertThat(state(meters)).isEqualTo(1);
                assertThat(send(proxy, "qwen").attempts()).isZero();
                assertCount(meters, "qwen", "chat", "circuit_open", 1);
                assertThat(upstreamCalls.get()).isEqualTo(2);
                Thread.sleep(Duration.ofMillis(1100));
                send(proxy, "qwen");
                assertThat(halfOpen.get()).isEqualTo(2);
                assertThat(state(meters)).isZero();
            } finally {
                proxy.closeTransport();
            }
        }
    }

    private static double state(SimpleMeterRegistry meters) {
        return meters.get("llm.gateway.circuit.state").tag("breaker", "qwen:chat").gauge().value();
    }

    private static double fallback(SimpleMeterRegistry meters, String reason) {
        return meters.get("llm.gateway.fallbacks")
                .tags("from_provider", "qwen", "to_provider", "deepseek", "reason", reason).counter().count();
    }

    private static void assertCount(SimpleMeterRegistry meters, String provider, String endpoint,
            String outcome, double count) {
        assertThat(meters.get("llm.gateway.upstream.requests")
                .tags("provider", provider, "endpoint", endpoint, "outcome", outcome).counter().count()).isEqualTo(count);
    }

    private static GatewayProperties properties(FakeUpstream upstream, boolean fallback, String qwenCredential) {
        return new GatewayProperties(Duration.ofSeconds(1), Duration.ofMillis(500), DataSize.ofKilobytes(2),
                DataSize.ofKilobytes(1), new GatewayProperties.Provider(upstream.url("/qwen"), null, qwenCredential),
                new GatewayProperties.Provider(upstream.url("/deepseek"), null, PROVIDER_CREDENTIAL),
                new GatewayProperties.Provider(upstream.url("/openai"), null, PROVIDER_CREDENTIAL, "responses"),
                fallback, List.of(new GatewayProperties.Route(null, "qwen/*", null, List.of("deepseek/b"))),
                new GatewayProperties.CircuitBreakerSettings(4, 2, 50, Duration.ofSeconds(1), 1));
    }

    private static ProxyService.Result send(ProxyService proxy, String provider) {
        var body = FakeUpstream.JSON.createObjectNode();
        body.putArray("messages").addObject().put("role", "user").put("content", PROMPT);
        return proxy.route(ChatRoutes.CHAT, "obs-test", new ModelTarget(provider, "a"), body, FakeUpstream.JSON);
    }
}
