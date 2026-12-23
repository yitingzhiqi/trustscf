package io.github.yitingzhiqi.trustscf.common.tracing;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import io.micrometer.tracing.Tracer;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** A plain service with common-tracing on its classpath, against an OTLP collector stand-in. */
class CommonTracingTest {

    private static final String TRACE_ID = "4bf92f3577b34da6a3ce929d0e0e4736";
    private static final String TRACEPARENT = "00-" + TRACE_ID + "-00f067aa0ba902b7-01";
    private static final String ENDPOINT = "--management.opentelemetry.tracing.export.otlp.endpoint=";

    @Test
    void continuesTheCallersTraceAndExportsItWithoutManagementRequests() throws Exception {
        Queue<String> exported = new ConcurrentLinkedQueue<>();
        HttpServer collector = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        collector.createContext("/v1/traces", exchange -> {
            // Protobuf keeps strings as plain UTF-8, enough to see which spans were sent.
            exported.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.ISO_8859_1));
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        collector.start();
        try {
            try (var context = run(ENDPOINT + "http://127.0.0.1:" + collector.getAddress().getPort() + "/v1/traces",
                    "--management.opentelemetry.tracing.export.otlp.compression=none")) {
                assertThat(get(context, "/probe")).isEqualTo(TRACE_ID);
                assertThat(get(context, "/actuator/health")).contains("UP");
                assertThat(get(context, "/readyz")).contains("UP");
            }
            // Closing the context flushes the batch processor.
            assertThat(String.join("", exported)).contains("tracing-test", "/probe")
                    .doesNotContain("/actuator", "/readyz");
        } finally {
            collector.stop(0);
        }
    }

    @Test
    void withoutACollectorAddressItStillTracesButHasNoExporter() throws Exception {
        try (var context = run()) {
            assertThat(get(context, "/probe")).isEqualTo(TRACE_ID);
            assertThat(context.getBeansOfType(io.opentelemetry.sdk.trace.export.SpanExporter.class)).isEmpty();
        }
    }

    @Test
    void anUnreachableCollectorDoesNotFailRequests() throws Exception {
        // Port 1 on loopback refuses connections.
        try (var context = run(ENDPOINT + "http://127.0.0.1:1/v1/traces")) {
            assertThat(get(context, "/probe")).isEqualTo(TRACE_ID);
        }
    }

    private static ConfigurableApplicationContext run(String... args) {
        var all = new java.util.ArrayList<>(java.util.List.of("--server.port=0", "--spring.application.name=tracing-test",
                "--management.endpoint.health.probes.enabled=true",
                "--management.endpoint.health.probes.add-additional-paths=true"));
        all.addAll(java.util.List.of(args));
        return SpringApplication.run(TestApplication.class, all.toArray(String[]::new));
    }

    private static String get(ConfigurableApplicationContext context, String path) throws Exception {
        int port = ((WebServerApplicationContext) context).getWebServer().getPort();
        try (var client = HttpClient.newHttpClient()) {
            var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                    .header("traceparent", TRACEPARENT).build();
            return client.send(request, HttpResponse.BodyHandlers.ofString()).body();
        }
    }

    @SpringBootConfiguration
    @EnableAutoConfiguration
    @RestController
    static class TestApplication {

        private final Tracer tracer;

        TestApplication(Tracer tracer) {
            this.tracer = tracer;
        }

        @GetMapping("/probe")
        String probe() {
            var span = tracer.currentSpan();
            return span == null ? "none" : span.context().traceId();
        }
    }
}
