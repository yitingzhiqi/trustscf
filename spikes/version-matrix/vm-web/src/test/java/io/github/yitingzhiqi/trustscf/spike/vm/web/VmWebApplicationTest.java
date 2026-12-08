package io.github.yitingzhiqi.trustscf.spike.vm.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.server.LocalServerPort;

@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
class VmWebApplicationTest {

    private static HttpClient http;

    @LocalServerPort
    int port;

    @BeforeAll
    static void createClient() {
        http = HttpClient.newHttpClient();
    }

    @AfterAll
    static void closeClient() {
        http.close();
    }

    private HttpResponse<String> get(String path) throws IOException, InterruptedException {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).GET().build();
        return http.send(request, HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void healthEndpointReportsUp() throws Exception {
        var response = get("/actuator/health");

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).contains("\"status\":\"UP\"");
    }

    @Test
    void requestIsServedByJdk25OnAVirtualThread() throws Exception {
        var response = get("/api/runtime");

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body())
                .contains("\"javaVersion\":\"25")
                .contains("\"springBootVersion\":\"4.0.")
                .contains("\"virtualThread\":true");
    }

    @Test
    void unknownPathReturns404() throws Exception {
        assertThat(get("/api/does-not-exist").statusCode()).isEqualTo(404);
    }
}
