package io.github.yitingzhiqi.trustscf.spike.vm.cloud;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.cloud.client.discovery.DiscoveryClient;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * Unit-level check that runs in {@code make verify}: the Spring Cloud and Nacos
 * auto-configurations load on JDK 25 even with Nacos switched off. The real
 * Nacos round trip is covered by {@link NacosRoundTripIT}.
 */
@SpringBootTest(
        webEnvironment = WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.cloud.nacos.discovery.enabled=false",
            "spring.cloud.nacos.config.enabled=false",
            "spring.config.import="
        })
class VmCloudApplicationTest {

    @LocalServerPort
    int port;

    @Autowired
    DiscoveryClient discoveryClient;

    @Test
    void startsAndReportsHealthyWithoutNacos() throws Exception {
        try (var http = HttpClient.newHttpClient()) {
            var response = http.send(
                    HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/actuator/health")).build(),
                    HttpResponse.BodyHandlers.ofString());

            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(response.body()).contains("\"status\":\"UP\"");
        }
    }

    @Test
    void fallsBackToLocalDefaultWhenNacosConfigIsDisabled() throws Exception {
        try (var http = HttpClient.newHttpClient()) {
            var response = http.send(
                    HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/greeting")).build(),
                    HttpResponse.BodyHandlers.ofString());

            assertThat(response.body()).isEqualTo("local-default");
        }
    }

    @Test
    void springCloudDiscoveryAbstractionIsWired() {
        assertThat(discoveryClient).isNotNull();
    }
}
