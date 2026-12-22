package io.github.yitingzhiqi.trustscf.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import com.nimbusds.jwt.SignedJWT;
import java.util.List;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** Demo login switched on (T601): one-click tokens that pass the gateway's own checks. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "trustscf.gateway.demo-login.enabled=true",
        // Prove that even at DEBUG nothing prints a minted token.
        "logging.level.org.springframework.security=DEBUG",
        "logging.level.org.springframework.web=DEBUG"})
@Import(GatewayEdgeTest.LimiterConfig.class)
@ExtendWith(OutputCaptureExtension.class)
class DemoLoginTest {

    static final StubUpstream LEDGER = new StubUpstream("ledger");
    static final Pattern ACCESS_TOKEN = Pattern.compile("\"accessToken\":\"([^\"]+)\"");

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("trustscf.gateway.jwt.secret", () -> TestTokens.SECRET);
        registry.add("trustscf.gateway.jwt.issuer", () -> TestTokens.ISSUER);
        registry.add("trustscf.gateway.routes.ledger.uri", LEDGER::uri);
    }

    @AfterAll
    static void stopUpstream() {
        LEDGER.close();
    }

    @LocalServerPort
    int port;

    GatewayClient client;

    @BeforeEach
    void setUp() {
        client = new GatewayClient(port);
    }

    private String login(String persona) throws Exception {
        var response = client.post(DemoLoginConfig.PATH, "application/json", "{\"persona\":\"" + persona + "\"}");
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().firstValue("Cache-Control")).hasValue("no-store");
        var matcher = ACCESS_TOKEN.matcher(response.body());
        assertThat(matcher.find()).isTrue();
        return matcher.group(1);
    }

    @Test
    void eachPersonaGetsATokenThatTheGatewayAcceptsAndForwardsAsItsIdentity() throws Exception {
        record Expected(String persona, String caller, String role) {
        }
        for (var e : List.of(new Expected("BUYER", "BUYER-0001", "BUYER"),
                new Expected("SUPPLIER", "SUPPLIER-0001", "SUPPLIER"),
                new Expected("FUNDER", "FUNDER-0001", "FUNDER"),
                new Expected("OPERATOR", "OPERATOR-0001", "OPERATOR"))) {
            var response = client.post(DemoLoginConfig.PATH, "application/json", "{\"persona\":\"" + e.persona() + "\"}");
            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(response.body()).contains("\"tokenType\":\"Bearer\"", "\"expiresIn\":900",
                    "\"callerId\":\"" + e.caller() + "\"", "\"roles\":[\"" + e.role() + "\"]");

            var token = login(e.persona());
            var forwarded = client.getAs(token, "/api/ledger/anchors/demo-key/verification");
            assertThat(forwarded.statusCode()).isEqualTo(200);
            assertThat(forwarded.body()).contains("\"service\":\"ledger\"", "\"caller\":\"" + e.caller() + "\"",
                    "\"roles\":\"" + e.role() + "\"", "\"authorization\":\"\"");
        }
    }

    @Test
    void tokenLivesFifteenMinutesAndCarriesThePlatformClaims() throws Exception {
        var claims = SignedJWT.parse(login("FUNDER")).getJWTClaimsSet();
        assertThat(claims.getExpirationTime().getTime() - claims.getIssueTime().getTime()).isEqualTo(900_000L);
        assertThat(claims.getIssuer()).isEqualTo(TestTokens.ISSUER);
        assertThat(claims.getAudience()).containsExactly(TestTokens.AUDIENCE);
        assertThat(claims.getSubject()).isEqualTo("FUNDER-0001");
        assertThat(claims.getStringListClaim("roles")).containsExactly("FUNDER");
    }

    @Test
    void unknownMissingOrUnreadablePersonaIs400WithoutEchoingTheInput() throws Exception {
        for (var body : List.of("{\"persona\":\"ADMIN\"}", "{\"persona\":\"buyer\"}", "{}", "{\"persona\":null}",
                "not json <script>", "")) {
            var response = client.post(DemoLoginConfig.PATH, "application/json", body);
            assertThat(response.statusCode()).as(body).isEqualTo(400);
            assertThat(response.body()).contains("\"code\":\"COMMON.BAD_REQUEST\"", "\"requestId\":\"")
                    .doesNotContain("accessToken", "ADMIN", "script");
        }
        var noContentType = client.post(DemoLoginConfig.PATH, null, "{\"persona\":\"BUYER\"}");
        assertThat(noContentType.statusCode()).isEqualTo(400);
        var plainText = client.post(DemoLoginConfig.PATH, "text/plain", "{\"persona\":\"BUYER\"}");
        assertThat(plainText.statusCode()).isEqualTo(400);
    }

    @Test
    void otherMethodsAre405() throws Exception {
        var response = client.get(DemoLoginConfig.PATH);
        assertThat(response.statusCode()).isEqualTo(405);
        assertThat(response.body()).contains("\"code\":\"COMMON.METHOD_NOT_ALLOWED\"").doesNotContain("accessToken");
    }

    @Test
    void apiStillNeedsAToken() throws Exception {
        assertThat(client.get("/api/ledger/anchors/x/verification").statusCode()).isEqualTo(401);
    }

    @Test
    void neverLogsATokenEvenAtDebug(CapturedOutput output) throws Exception {
        var token = login("BUYER");
        client.getAs(token, "/api/ledger/anchors/demo-key/verification");
        var signature = token.substring(token.lastIndexOf('.') + 1);
        assertThat(output.getAll()).doesNotContain(token).doesNotContain(signature);
    }
}
