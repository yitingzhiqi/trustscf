package io.github.yitingzhiqi.trustscf.common.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

class PrometheusDefaultsTest {

    @Test
    void exposesHttpHistogramWithApplicationTagAndTwoSecondBucket() throws Exception {
        try (var context = SpringApplication.run(TestApplication.class, "--server.port=0",
                "--spring.application.name=prometheus-defaults-test");
                var client = HttpClient.newHttpClient()) {
            int port = ((WebServerApplicationContext) context).getWebServer().getPort();
            assertThat(get(client, port, "/probe").statusCode()).isEqualTo(200);
            var scrape = get(client, port, "/actuator/prometheus");
            assertThat(scrape.statusCode()).isEqualTo(200);
            assertThat(scrape.body().lines()).anyMatch(line ->
                    line.startsWith("http_server_requests_seconds_bucket{")
                            && line.contains("application=\"prometheus-defaults-test\"")
                            && line.contains("uri=\"/probe\"") && line.contains("le=\"2.0\""));
        }
    }

    @Test
    void servicePropertiesOverrideCommonDefaults() throws Exception {
        try (var context = SpringApplication.run(TestApplication.class, "--server.port=0",
                "--spring.application.name=prometheus-override-test", "--management.endpoints.web.exposure.include=health",
                "--management.metrics.tags.application=override",
                "--management.metrics.distribution.percentiles-histogram.http.server.requests=false",
                "--management.metrics.distribution.slo.http.server.requests=3s");
                var client = HttpClient.newHttpClient()) {
            var environment = context.getEnvironment();
            int port = ((WebServerApplicationContext) context).getWebServer().getPort();
            assertThat(get(client, port, "/actuator/prometheus").statusCode()).isEqualTo(404);
            assertThat(environment.getProperty("management.metrics.tags.application")).isEqualTo("override");
            assertThat(environment.getProperty("management.metrics.distribution.percentiles-histogram.http.server.requests"))
                    .isEqualTo("false");
            assertThat(environment.getProperty("management.metrics.distribution.slo.http.server.requests")).isEqualTo("3s");
        }
    }

    private static HttpResponse<String> get(HttpClient client, int port, String path) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).build();
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }

    @SpringBootConfiguration
    @EnableAutoConfiguration
    @RestController
    static class TestApplication {

        @GetMapping("/probe")
        String probe() {
            return "ok";
        }
    }
}
