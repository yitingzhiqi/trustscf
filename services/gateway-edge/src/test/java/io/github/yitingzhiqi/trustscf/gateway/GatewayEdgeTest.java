package io.github.yitingzhiqi.trustscf.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * The whole gateway against stub upstreams, without Redis (rate limiting is replaced by an
 * in-memory limiter here and tested on real Redis in {@code GatewayEdgeRedisIT}).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        // Prove that even at DEBUG, Spring's own request logging does not print tokens.
        "logging.level.org.springframework.security=DEBUG",
        "logging.level.org.springframework.cloud.gateway=DEBUG",
        "logging.level.org.springframework.web=DEBUG"})
@Import(GatewayEdgeTest.LimiterConfig.class)
@ExtendWith(OutputCaptureExtension.class)
class GatewayEdgeTest {

    static final int ALLOWANCE = 5;

    static final StubUpstream SCF = new StubUpstream("scf-core");
    static final StubUpstream RECONCILE = new StubUpstream("reconcile");
    static final StubUpstream LEDGER = new StubUpstream("ledger");
    static final StubUpstream IOT = new StubUpstream("iot-ingest");
    static final EventStreamUpstream KNOWLEDGE = new EventStreamUpstream();
    static final StubUpstream LLM = new StubUpstream("llm-gateway");
    static final StubUpstream MCP = new StubUpstream("mcp-server");
    /** Nothing listens here: the route's upstream is down. */
    static final String DOWN_UPSTREAM = deadAddress();

    @TestConfiguration(proxyBeanMethods = false)
    static class LimiterConfig {
        @Bean
        @Primary
        InMemoryRateLimiter inMemoryRateLimiter() {
            return new InMemoryRateLimiter(ALLOWANCE);
        }
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("trustscf.gateway.jwt.secret", () -> TestTokens.SECRET);
        registry.add("trustscf.gateway.jwt.issuer", () -> TestTokens.ISSUER);
        registry.add("trustscf.gateway.routes.scf-core.uri", SCF::uri);
        registry.add("trustscf.gateway.routes.reconcile.uri", RECONCILE::uri);
        registry.add("trustscf.gateway.routes.ledger.uri", LEDGER::uri);
        registry.add("trustscf.gateway.routes.iot-ingest.uri", IOT::uri);
        registry.add("trustscf.gateway.routes.knowledge.uri", KNOWLEDGE::uri);
        registry.add("trustscf.gateway.routes.llm-gateway.uri", LLM::uri);
        registry.add("trustscf.gateway.routes.mcp-server.uri", MCP::uri);
        registry.add("trustscf.gateway.routes.down.path", () -> "/api/down/**");
        registry.add("trustscf.gateway.routes.down.uri", () -> DOWN_UPSTREAM);
        registry.add("trustscf.gateway.routes.nohost.path", () -> "/api/nohost/**");
        registry.add("trustscf.gateway.routes.nohost.uri", () -> "http://no-such-service.invalid:8080");
    }

    private static String deadAddress() {
        try (var socket = new java.net.ServerSocket(0)) {
            return "http://127.0.0.1:" + socket.getLocalPort();
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @AfterAll
    static void stopUpstreams() {
        SCF.close();
        RECONCILE.close();
        LEDGER.close();
        IOT.close();
        KNOWLEDGE.close();
        LLM.close();
        MCP.close();
    }

    @LocalServerPort
    int port;

    @Autowired
    InMemoryRateLimiter limiter;

    GatewayClient client;

    @BeforeEach
    void setUp() {
        client = new GatewayClient(port);
        limiter.used.clear();
    }

    // ---- routing ----------------------------------------------------------------------------

    @Test
    void routesEachPublicPrefixToItsServiceWithThePathUnchanged() throws Exception {
        var token = TestTokens.valid("partner-a");
        assertThat(client.getAs(token, "/api/scf/receivables/42?page=1").body())
                .contains("\"service\":\"scf-core\"", "\"path\":\"/api/scf/receivables/42?page=1\"");
        assertThat(client.getAs(token, "/api/reconcile/batches").body()).contains("\"service\":\"reconcile\"");
        assertThat(client.getAs(token, "/api/ledger/anchors/abc").body()).contains("\"service\":\"ledger\"");
    }

    @Test
    void iotIngestRouteIsReadOnlyAndLimitedToBatchWindows() throws Exception {
        // T602: the web demo reads batch windows; device key registration must stay internal.
        var token = TestTokens.valid("partner-a");
        assertThat(client.getAs(token, "/api/iot/batches/BATCH-00000/windows").body())
                .contains("\"service\":\"iot-ingest\"", "\"path\":\"/api/iot/batches/BATCH-00000/windows\"");
        var before = IOT.hits();
        assertThat(client.sendAs(token, "POST", "/api/iot/batches/BATCH-00000/windows").statusCode()).isEqualTo(404);
        assertThat(client.sendAs(token, "PUT", "/api/iot/devices/DEV-000000/public-key").statusCode()).isEqualTo(404);
        assertThat(client.getAs(token, "/api/iot/devices/DEV-000000/public-key").statusCode()).isEqualTo(404);
        assertThat(IOT.hits()).isEqualTo(before);
    }

    @Test
    void mcpNeedsATokenAndForwardsTheVerifiedCaller() throws Exception {
        // T626: mcp-server reads every service as the caller it is told about, so this is where that is decided.
        assertThat(client.sendAs(TestTokens.valid("partner-a"), "POST", "/api/mcp").body())
                .contains("\"service\":\"mcp-server\"", "\"caller\":\"partner-a\"", "\"path\":\"/api/mcp\"");
        var before = MCP.hits();
        assertThat(client.sendAs("not-a-token", "POST", "/api/mcp").statusCode()).isEqualTo(401);
        assertThat(client.sendAs(TestTokens.valid("partner-a"), "POST", "/api/mcp/other").statusCode()).isEqualTo(404);
        assertThat(client.sendAs(TestTokens.valid("partner-a"), "DELETE", "/api/mcp").statusCode()).isEqualTo(404);
        assertThat(MCP.hits()).isEqualTo(before);
    }

    @Test
    void eventStreamsArePassedOnEventByEvent() throws Exception {
        // T622: the upstream sends its second event only once the caller has read the first one, so a gateway that
        // collected the response would never get here.
        try (var body = client.streamAs(TestTokens.valid("partner-a"), "/api/knowledge/answer/stream").body();
                var lines = new BufferedReader(new InputStreamReader(body, StandardCharsets.UTF_8))) {
            assertThat(lines.readLine()).isEqualTo("data: first");
            KNOWLEDGE.sendSecond();
            assertThat(lines.readLine()).isEmpty();
            assertThat(lines.readLine()).isEqualTo("data: second");
        }
    }

    @Test
    void llmGatewayRouteOnlyForwardsReadsOfTheOperatorReports() throws Exception {
        // T621: the admin page reads usage; the model endpoints spend money and must stay internal.
        var token = TestTokens.valid("partner-a");
        assertThat(client.getAs(token, "/api/llm-gateway/ops/usage?from=2026-12-01&to=2026-12-02").body())
                .contains("\"service\":\"llm-gateway\"", "\"caller\":\"partner-a\"",
                        "\"path\":\"/api/llm-gateway/ops/usage?from=2026-12-01&to=2026-12-02\"");
        var before = LLM.hits();
        assertThat(client.sendAs(token, "POST", "/api/llm-gateway/ops/usage").statusCode()).isEqualTo(404);
        for (var path : List.of("/api/llm-gateway/v1/usage", "/api/llm-gateway/ops/../../../v1/usage",
                "/api/llm-gateway/ops/%2e%2e/%2e%2e/%2e%2e/v1/usage")) {
            assertThat(client.getAs(token, path).statusCode()).as(path).isGreaterThanOrEqualTo(400);
        }
        for (var path : List.of("/v1/usage", "/v1/chat/completions")) {
            assertThat(client.getAs(token, path).statusCode()).as(path).isEqualTo(403);
        }
        assertThat(LLM.hits()).isEqualTo(before);
    }

    @Test
    void unknownApiPrefixIs404AndNothingElseIsExposed() throws Exception {
        var token = TestTokens.valid("partner-a");
        var notFound = client.getAs(token, "/api/unknown/x", "X-Request-Id", "req-404");
        assertThat(notFound.statusCode()).isEqualTo(404);
        assertThat(notFound.body()).contains("\"code\":\"COMMON.NOT_FOUND\"", "\"requestId\":\"req-404\"");
        // Paths outside /api are denied, even with a valid token (no accidental exposure).
        assertThat(client.getAs(token, "/actuator/env").statusCode()).isEqualTo(403);
        assertThat(client.get("/actuator/env").statusCode()).isEqualTo(401);
    }

    @Test
    void unreachableUpstreamIs503WithoutRevealingItsAddress() throws Exception {
        var response = client.getAs(TestTokens.valid("partner-a"), "/api/down/x", "X-Request-Id", "req-503");
        assertThat(response.statusCode()).isEqualTo(503);
        assertThat(response.body()).contains("\"code\":\"COMMON.DEPENDENCY_UNAVAILABLE\"", "\"requestId\":\"req-503\"")
                .doesNotContain("127.0.0.1", "Connection refused");
        assertThat(response.headers().firstValue("X-Request-Id")).hasValue("req-503");

        var noHost = client.getAs(TestTokens.valid("partner-a"), "/api/nohost/x");
        assertThat(noHost.statusCode()).isEqualTo(503);
        assertThat(noHost.body()).contains("\"code\":\"COMMON.DEPENDENCY_UNAVAILABLE\"").doesNotContain("invalid");
    }

    @Test
    void demoLoginIsOffByDefaultAndMintsNothing() throws Exception {
        // T601: without GATEWAY_DEMO_LOGIN_ENABLED=true the path is just another denied, unauthenticated path.
        var response = client.post("/auth/demo/token", "application/json", "{\"persona\":\"BUYER\"}");
        assertThat(response.statusCode()).isEqualTo(401);
        assertThat(response.body()).contains("\"code\":\"COMMON.UNAUTHORIZED\"").doesNotContain("accessToken");
    }

    @Test
    void internalEndpointsAreNeverForwarded() throws Exception {
        var before = SCF.hits();
        var response = client.getAs(TestTokens.valid("partner-a"), "/api/scf/internal/anything");
        assertThat(response.statusCode()).isEqualTo(403);
        assertThat(response.body()).contains("\"code\":\"COMMON.FORBIDDEN\"");
        assertThat(SCF.hits()).isEqualTo(before);
    }

    @Test
    void probesAreOpenWithoutAToken() throws Exception {
        for (var path : new String[] {"/livez", "/readyz", "/actuator/health/liveness", "/actuator/health/readiness"}) {
            var response = client.get(path);
            assertThat(response.statusCode()).as(path).isEqualTo(200);
            assertThat(response.body()).as(path).contains("\"status\":\"UP\"").doesNotContain("components");
        }
    }

    // ---- identity headers -------------------------------------------------------------------

    @Test
    void upstreamGetsTheVerifiedCallerAndNeverTheToken() throws Exception {
        var body = client.getAs(TestTokens.valid("partner-a"), "/api/scf/x",
                "X-Caller-Id", "someone-else", "X-Request-Id", "req-123", "Cookie", "session=abc").body();
        assertThat(body).contains("\"caller\":\"partner-a\"", "\"authorization\":\"\"", "\"cookie\":\"\"",
                "\"requestId\":\"req-123\"");
    }

    @Test
    void everyTraceStartsHereAndTheAccessLogNamesIt(CapturedOutput output) throws Exception {
        var clientTrace = "4bf92f3577b34da6a3ce929d0e0e4736";
        var body = client.getAs(TestTokens.valid("partner-a"), "/api/scf/x", "X-Request-Id", "req-trace",
                // Sampled flag 00: a client must not be able to switch tracing off either.
                "traceparent", "00-" + clientTrace + "-00f067aa0ba902b7-00", "baggage", "forged=1").body();
        assertThat(body).contains("\"baggage\":\"\"").doesNotContain(clientTrace);
        var parent = java.util.regex.Pattern.compile("\"traceparent\":\"00-([0-9a-f]{32})-[0-9a-f]{16}-01\"")
                .matcher(body);
        assertThat(parent.find()).as(body).isTrue();
        org.awaitility.Awaitility.await().untilAsserted(() -> assertThat(output.getOut().lines()
                .filter(line -> line.contains("req-trace") && line.contains("\"access\"")))
                .singleElement().asString().contains(parent.group(1)));
    }

    @Test
    void upstreamGetsTheVerifiedRolesAndNeverForgedOnes() throws Exception {
        var withRoles = TestTokens.sign(TestTokens.KEY,
                b -> b.subject("funder-1").claim("roles", List.of("FUNDER", "BUYER", "FUNDER")));
        assertThat(client.getAs(withRoles, "/api/scf/x", "X-Caller-Roles", "ADMIN").body())
                .contains("\"caller\":\"funder-1\"", "\"roles\":\"BUYER,FUNDER\"");

        // Any scf-core party id is a valid caller id, colons included.
        var colon = TestTokens.sign(TestTokens.KEY, b -> b.subject("BUYER:001").claim("roles", List.of("BUYER")));
        assertThat(client.getAs(colon, "/api/scf/x").body()).contains("\"caller\":\"BUYER:001\"");

        // No roles claim: a client-sent header is dropped, not passed through.
        assertThat(client.getAs(TestTokens.valid("partner-a"), "/api/scf/x", "X-Caller-Roles", "FUNDER").body())
                .contains("\"caller\":\"partner-a\"", "\"roles\":\"\"");
    }

    @Test
    void requestIdIsGeneratedWhenMissingOrMalformedAndReturnedToTheClient() throws Exception {
        var response = client.getAs(TestTokens.valid("partner-a"), "/api/scf/x", "X-Request-Id", "bad id\twith tab");
        var id = response.headers().firstValue("X-Request-Id").orElseThrow();
        assertThat(id).matches("[0-9a-f-]{36}");
        assertThat(response.body()).contains("\"requestId\":\"" + id + "\"");
    }

    // ---- authentication ---------------------------------------------------------------------

    @Test
    void missingTokenIs401InThePlatformErrorFormat() throws Exception {
        var before = SCF.hits();
        var response = client.get("/api/scf/x", "X-Request-Id", "req-401");
        assertThat(response.statusCode()).isEqualTo(401);
        assertThat(response.headers().firstValue("WWW-Authenticate")).hasValue("Bearer");
        assertThat(response.headers().firstValue("Content-Type")).hasValue("application/problem+json");
        assertThat(response.body()).contains("\"status\":401", "\"code\":\"COMMON.UNAUTHORIZED\"",
                "\"requestId\":\"req-401\"");
        assertThat(SCF.hits()).isEqualTo(before);
    }

    @Test
    void rejectsEveryKindOfBadToken() throws Exception {
        var otherKey = "another-key-that-is-at-least-32-bytes!".getBytes(StandardCharsets.UTF_8);
        var past = Date.from(Instant.now().minusSeconds(600));
        var bad = new String[] {
            "not-a-jwt",
            TestTokens.sign(otherKey, b -> b),                                       // wrong signature
            TestTokens.sign(TestTokens.KEY, b -> b.expirationTime(past)),            // expired
            TestTokens.sign(TestTokens.KEY, b -> b.expirationTime(null)),            // never expires
            TestTokens.sign(TestTokens.KEY, b -> b.issuer("someone-else")),          // wrong issuer
            TestTokens.sign(TestTokens.KEY, b -> b.audience("other-api")),           // wrong audience
            TestTokens.sign(TestTokens.KEY, b -> b.subject(null)),                   // no caller
            TestTokens.sign(TestTokens.KEY, b -> b.subject("evil\ncaller")),         // caller id not plain
            TestTokens.unsigned("partner-a"),                                        // alg: none
            TestTokens.sign(TestTokens.KEY, b -> b.claim("roles", "FUNDER")),          // roles not a list
            TestTokens.sign(TestTokens.KEY, b -> b.claim("roles", List.of("FUNDER,ADMIN"))), // smuggled comma
            TestTokens.sign(TestTokens.KEY, b -> b.claim("roles", List.of("funder"))),  // not upper case
            TestTokens.sign(TestTokens.KEY, b -> b.claim("roles", List.of("A", "B", "C", "D", "E", "F", "G", "H",
                    "I"))),                                                           // too many
        };
        var before = SCF.hits();
        for (var token : bad) {
            var response = client.getAs(token, "/api/scf/x");
            assertThat(response.statusCode()).as(token).isEqualTo(401);
            // The client is not told why: no hint for someone probing tokens.
            assertThat(response.body()).as(token).doesNotContain("expired", "signature", "aud", "iss");
        }
        assertThat(SCF.hits()).isEqualTo(before);
    }

    @Test
    void tokenInTheQueryStringIsNotAccepted() throws Exception {
        var response = client.get("/api/scf/x?access_token=" + TestTokens.valid("partner-a"));
        assertThat(response.statusCode()).isEqualTo(401);
    }

    // ---- rate limiting wiring ---------------------------------------------------------------

    @Test
    void overTheLimitIs429PerCallerAndDoesNotReachUpstream() throws Exception {
        var a = TestTokens.valid("partner-a");
        for (int i = 0; i < ALLOWANCE; i++) {
            assertThat(client.getAs(a, "/api/scf/x").statusCode()).isEqualTo(200);
        }
        var before = SCF.hits();
        var limited = client.getAs(a, "/api/scf/x", "X-Request-Id", "req-429");
        assertThat(limited.statusCode()).isEqualTo(429);
        assertThat(limited.headers().firstValue("Content-Type")).hasValue("application/problem+json");
        assertThat(limited.headers().firstValue("X-Request-Id")).hasValue("req-429");
        assertThat(limited.body()).contains("\"status\":429", "\"code\":\"COMMON.TOO_MANY_REQUESTS\"",
                "\"requestId\":\"req-429\"");
        assertThat(SCF.hits()).isEqualTo(before);
        // Another caller has its own budget.
        assertThat(client.getAs(TestTokens.valid("partner-b"), "/api/scf/x").statusCode()).isEqualTo(200);
        assertThat(limiter.used).containsOnlyKeys("trustscf:gateway-edge:caller:partner-a",
                "trustscf:gateway-edge:caller:partner-b");
    }

    // ---- logging ----------------------------------------------------------------------------

    @Test
    void tokensAndSensitiveHeadersNeverReachTheLogs(CapturedOutput output) throws Exception {
        var good = TestTokens.valid("partner-log");
        var bad = TestTokens.sign("another-key-that-is-at-least-32-bytes!".getBytes(StandardCharsets.UTF_8), b -> b);
        client.getAs(good, "/api/scf/logged", "Cookie", "session=cookie-secret-value", "X-Api-Key", "api-key-secret");
        client.getAs(bad, "/api/scf/logged");
        client.get("/api/scf/logged?access_token=" + good);

        var logs = output.getAll();
        assertThat(logs).contains("\"message\":\"access\"", "partner-log");
        for (var secret : new String[] {good, bad, signature(good), signature(bad), "cookie-secret-value",
                "api-key-secret"}) {
            assertThat(logs).doesNotContain(secret);
        }
    }

    private static String signature(String jwt) {
        return jwt.substring(jwt.lastIndexOf('.') + 1);
    }
}
