package io.github.yitingzhiqi.trustscf.demo;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;

/** The whole service on real MySQL and Redis: health, error shape and both idempotency guards. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestContainersConfig.class)
class DemoServiceIT {

    @LocalServerPort
    int port;

    @Autowired
    StringRedisTemplate redis;

    private final HttpClient http = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).build();

    private HttpResponse<String> get(String path) throws IOException, InterruptedException {
        return http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> createOrder(String idempotencyKey, String body) throws IOException, InterruptedException {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/demo/orders"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (idempotencyKey != null) {
            request.header("Idempotency-Key", idempotencyKey);
        }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static String redisKey(String idempotencyKey) {
        return "idem:demo-service:" + DemoOrderService.CREATE_SCOPE + ":" + idempotencyKey;
    }

    @Test
    void healthLivenessAndReadinessAreUpWithoutDetails() throws Exception {
        for (var path : new String[] {"/actuator/health", "/actuator/health/liveness", "/actuator/health/readiness",
                "/livez", "/readyz"}) {
            var response = get(path);
            assertThat(response.statusCode()).as(path).isEqualTo(200);
            assertThat(response.body()).as(path).contains("\"status\":\"UP\"").doesNotContain("components", "details");
        }
    }

    @Test
    void onlyHealthAndInfoAreExposed() throws Exception {
        assertThat(get("/actuator/env").statusCode()).isEqualTo(404);
        assertThat(get("/actuator/beans").statusCode()).isEqualTo(404);
    }

    @Test
    void duplicateRequestIsRejectedByRedisFastPath() throws Exception {
        var key = UUID.randomUUID().toString();

        var first = createOrder(key, "{\"sku\":\"FRUIT-001\",\"quantity\":3}");
        var second = createOrder(key, "{\"sku\":\"FRUIT-001\",\"quantity\":3}");

        assertThat(first.statusCode()).isEqualTo(201);
        assertThat(redis.opsForValue().get(redisKey(key))).as("fast path recorded DONE").isEqualTo("DONE");
        assertThat(second.statusCode()).isEqualTo(409);
        assertThat(second.body()).contains("\"code\":\"COMMON.DUPLICATE_REQUEST\"");
    }

    @Test
    void uniqueIndexStillStopsADuplicateWhenRedisLostTheKey() throws Exception {
        var key = UUID.randomUUID().toString();
        assertThat(createOrder(key, "{\"sku\":\"FRUIT-002\",\"quantity\":1}").statusCode()).isEqualTo(201);

        // Simulate a Redis failover that lost the DONE record.
        assertThat(redis.delete(redisKey(key))).isTrue();
        var replay = createOrder(key, "{\"sku\":\"FRUIT-002\",\"quantity\":1}");

        assertThat(replay.statusCode()).isEqualTo(409);
        assertThat(replay.body()).contains("\"code\":\"COMMON.DUPLICATE_REQUEST\"");
        // The rejected replay released its Redis claim; the database row is what keeps rejecting it.
        assertThat(createOrder(key, "{\"sku\":\"FRUIT-002\",\"quantity\":1}").statusCode()).isEqualTo(409);
    }

    @Test
    void createdOrderCanBeReadBack() throws Exception {
        var created = createOrder(UUID.randomUUID().toString(), "{\"sku\":\"FRUIT-003\",\"quantity\":7}");
        var id = created.body().replaceAll("\\D", "");

        var response = get("/api/demo/orders/" + id);

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).contains("\"sku\":\"FRUIT-003\"").contains("\"quantity\":7");
    }

    @Test
    void errorsUseTheUnifiedShape() throws Exception {
        var notFound = get("/api/demo/orders/999999999");
        var invalid = createOrder(UUID.randomUUID().toString(), "{\"sku\":\"\",\"quantity\":0}");
        var noKey = createOrder(null, "{\"sku\":\"FRUIT-004\",\"quantity\":1}");

        assertThat(notFound.statusCode()).isEqualTo(404);
        assertThat(notFound.headers().firstValue("Content-Type")).hasValueSatisfying(
                type -> assertThat(type).startsWith("application/problem+json"));
        assertThat(notFound.body()).contains("\"code\":\"DEMO.ORDER_NOT_FOUND\"").contains("\"requestId\":\"");
        assertThat(invalid.statusCode()).isEqualTo(400);
        assertThat(invalid.body()).contains("\"code\":\"COMMON.VALIDATION_FAILED\"");
        assertThat(noKey.statusCode()).isEqualTo(400);
        assertThat(noKey.body()).contains("\"code\":\"COMMON.IDEMPOTENCY_KEY_MISSING\"");
    }
}
