package io.github.yitingzhiqi.trustscf.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Per-caller rate limiting on a real Redis (T108 acceptance: "over the limit returns 429"), and
 * what happens when Redis goes away. Replenish 1/s, burst 3: the fourth back-to-back call is
 * rejected.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "trustscf.gateway.rate-limit.replenish-rate=1",
        "trustscf.gateway.rate-limit.burst-capacity=3",
        "trustscf.gateway.rate-limit.key-prefix=it-gateway"})
@Testcontainers
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class GatewayEdgeRedisIT {

    @Container
    @ServiceConnection(name = "redis")
    static final GenericContainer<?> REDIS = new GenericContainer<>(TestContainersConfig.REDIS).withExposedPorts(6379);

    static final StubUpstream SCF = new StubUpstream("scf-core");

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("trustscf.gateway.jwt.secret", () -> TestTokens.SECRET);
        registry.add("trustscf.gateway.jwt.issuer", () -> TestTokens.ISSUER);
        registry.add("trustscf.gateway.routes.scf-core.uri", SCF::uri);
    }

    @AfterAll
    static void stopUpstream() {
        SCF.close();
    }

    @LocalServerPort
    int port;

    @Autowired
    StringRedisTemplate redis;

    @Test
    @Order(1)
    void fourthBurstCallIs429WithRateLimitHeadersAndNeverReachesUpstream() throws Exception {
        var client = new GatewayClient(port);
        var token = TestTokens.valid("partner-redis");
        for (int i = 0; i < 3; i++) {
            var ok = client.getAs(token, "/api/scf/x");
            assertThat(ok.statusCode()).as("call %d", i + 1).isEqualTo(200);
            assertThat(ok.headers().firstValue("X-RateLimit-Burst-Capacity")).hasValue("3");
        }
        var before = SCF.hits();
        var limited = client.getAs(token, "/api/scf/x", "X-Request-Id", "req-redis-429");
        assertThat(limited.statusCode()).isEqualTo(429);
        assertThat(limited.headers().firstValue("X-RateLimit-Remaining")).hasValue("0");
        assertThat(limited.headers().firstValue("X-RateLimit-Burst-Capacity")).hasValue("3");
        assertThat(limited.body()).contains("\"code\":\"COMMON.TOO_MANY_REQUESTS\"", "\"requestId\":\"req-redis-429\"");
        assertThat(SCF.hits()).isEqualTo(before);

        // One bucket per route and verified caller, under the configured prefix.
        assertThat(redis.keys("request_rate_limiter.{scf-core.it-gateway:caller:partner-redis}.*"))
                .containsExactlyInAnyOrder("request_rate_limiter.{scf-core.it-gateway:caller:partner-redis}.tokens",
                        "request_rate_limiter.{scf-core.it-gateway:caller:partner-redis}.timestamp");

        // A different caller is not affected.
        assertThat(client.getAs(TestTokens.valid("partner-other"), "/api/scf/x").statusCode()).isEqualTo(200);

        // The bucket refills: after a little over a second one more call goes through.
        Thread.sleep(1_200);
        assertThat(client.getAs(token, "/api/scf/x").statusCode()).isEqualTo(200);
    }

    @Test
    @Order(2)
    void unauthenticatedCallsDoNotConsumeAnyBucket() throws Exception {
        var client = new GatewayClient(port);
        var keysBefore = redis.keys("request_rate_limiter.*").size();
        for (int i = 0; i < 5; i++) {
            assertThat(client.get("/api/scf/x").statusCode()).isEqualTo(401);
        }
        assertThat(redis.keys("request_rate_limiter.*")).hasSize(keysBefore);
    }

    @Test
    @Order(3)
    void whenRedisIsDownTheLimiterFailsOpenQuickly() throws Exception {
        REDIS.stop();
        var client = new GatewayClient(port);
        var start = System.nanoTime();
        var response = client.getAs(TestTokens.valid("partner-redis-down"), "/api/scf/x");
        var millis = (System.nanoTime() - start) / 1_000_000;
        // ADR-010: availability over strict limiting; the Redis timeout bounds the extra latency.
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(millis).isLessThan(3_000);
        // Authentication does not depend on Redis and still rejects bad calls.
        assertThat(client.get("/api/scf/x").statusCode()).isEqualTo(401);
    }
}
