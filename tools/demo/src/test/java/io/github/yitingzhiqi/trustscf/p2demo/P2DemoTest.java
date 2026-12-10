package io.github.yitingzhiqi.trustscf.p2demo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.github.yitingzhiqi.trustscf.p1demo.Api;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The driver against a stub of knowledge and the ledger: what it accepts, and that it stops on a wrong answer. */
class P2DemoTest {

    private static final String V2 = "/api/knowledge/documents/contract-purchase-0001/versions/2";
    private static final String PRICE_OK = """
            {"answered":true,"answer":"现行单价为 75790 元/吨 [1]。","citations":[
             {"number":1,"docId":"contract-purchase-0001","version":2,"section":"第二条","verification":"VERIFIED"}],
             "warnings":[]}""";
    private static final String CONFLICT_OK = """
            {"answered":true,"answer":"合同允许 15 分钟 [1]，制度 20 分钟告警 [2]，两者不同。","citations":[
             {"number":1,"docId":"contract-purchase-0001","version":2,"verification":"VERIFIED"},
             {"number":2,"docId":"policy-cold-chain-0001","version":1,"verification":"VERIFIED"}],"warnings":[]}""";
    private static final String REFUSED = """
            {"answered":false,"answer":"资料中没有相关内容。","refusalReason":"NO_EVIDENCE","citations":[],"warnings":[]}""";
    private static final String TAMPER_FLAGGED = """
            {"answered":false,"answer":"资料中没有相关内容。","refusalReason":"EVIDENCE_REJECTED","citations":[],
             "warnings":[{"type":"DOCUMENT_TAMPERED","docId":"contract-purchase-0001","version":2,"message":"changed"}]}""";

    private HttpServer server;
    private final Map<String, String> verification = new ConcurrentHashMap<>();
    private Function<String, String> answers;
    private final ByteArrayOutputStream printed = new ByteArrayOutputStream();

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/knowledge/documents/", ex -> {
            String path = ex.getRequestURI().getPath();
            String base = path.replaceAll("/(index|verification)$", "");
            if (path.endsWith("/index")) {
                reply(ex, "{\"status\":\"" + (base.equals(V2.replace("/2", "/1")) ? "SUPERSEDED" : "INDEXED")
                        + "\",\"chunks\":4}");
            } else if (path.endsWith("/verification")) {
                reply(ex, "{\"status\":\"" + verification.getOrDefault(base, "MATCH")
                        + "\",\"storedHash\":\"aaaaaaaaaaaaaaaa\",\"onChainHash\":\"bbbbbbbbbbbbbbbb\"}");
            } else {
                String[] p = path.split("/");
                reply(ex, "{\"contentHash\":\"cccccccccccccccc\",\"anchorKey\":\"DOC:" + p[4] + ":v" + p[6] + "\"}");
            }
        });
        server.createContext("/api/knowledge/answer", ex -> {
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            reply(ex, answers.apply(body));
        });
        server.createContext("/api/knowledge/search", ex -> reply(ex, """
                {"hits":[{"rank":1,"chunkId":"contract-purchase-0001:v2:3","docId":"contract-purchase-0001",
                  "rrfScore":0.0328,"rerankScore":0.91,"documentScore":0.88,"vectorRank":1,"keywordRank":2}],
                 "degraded":[],"debug":{"vector":[{}],"keyword":[{}],"fused":[{}],
                  "reranked":[{"chunkId":"contract-purchase-0001:v2:3","combined":1.35}]}}"""));
        server.createContext("/api/ledger/internal/messages", ex -> reply(ex, """
                [{"businessKey":"DOC:contract-purchase-0001:v2","txHash":"0xabcdef0123456789abcdef"}]"""));
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private P2Demo demo(String... phase) {
        String url = "http://127.0.0.1:" + server.getAddress().getPort();
        String[] base = {"--manifest", "unused", "--knowledge-url", url, "--ledger-url", url, "--wait", "PT2S"};
        String[] args = new String[base.length + phase.length];
        System.arraycopy(base, 0, args, 0, base.length);
        System.arraycopy(phase, 0, args, base.length, phase.length);
        return new P2Demo(P2Config.parse(args), Fixtures.story(), new Api(),
                new PrintStream(printed, true, StandardCharsets.UTF_8));
    }

    private static Function<String, String> storyAnswers(String price) {
        return body -> body.contains("单价") ? price : body.contains("超温") ? CONFLICT_OK : REFUSED;
    }

    @Test
    void storyPhasePrintsEveryStepWithTheChainTransaction() {
        answers = storyAnswers(PRICE_OK);

        demo().run();

        String out = printed.toString(StandardCharsets.UTF_8);
        assertThat(out).contains("[A1] contract-purchase-0001:v2", "tx 0xabcdef0123456789…", "[A2]", "[B1]", "[B2]",
                "[B3]", "refused: NO_EVIDENCE", "[B4]", "contract-purchase-0001:v2:3");
    }

    @Test
    void storyPhaseStopsOnAWrongFigure() {
        answers = storyAnswers(PRICE_OK.replace("75790", "68900"));

        assertThatThrownBy(() -> demo().run()).isInstanceOf(Api.DemoException.class)
                .hasMessageContaining("B1 does not state 75790");
    }

    @Test
    void storyPhaseWaitsForAnchoringAndGivesUpWithTheStatus() {
        answers = storyAnswers(PRICE_OK);
        verification.put(V2, "NOT_ANCHORED");

        assertThatThrownBy(() -> demo().run()).isInstanceOf(Api.DemoException.class)
                .hasMessageContaining("contract-purchase-0001:v2 not verified").hasMessageContaining("NOT_ANCHORED");
    }

    @Test
    void tamperedPhaseAcceptsAFlaggedRefusal() {
        verification.put(V2, "MISMATCH");
        answers = body -> TAMPER_FLAGGED;

        demo("--phase", "tampered", "--tampered-value", "68211").run();

        assertThat(printed.toString(StandardCharsets.UTF_8)).contains("[D1] contract-purchase-0001:v2 verification: MISMATCH",
                "[D1'] contract-purchase-0001:v1 verification: MATCH", "warning DOCUMENT_TAMPERED", "[D3]");
    }

    @Test
    void tamperedPhaseFailsWhenTheEditIsNotDetected() {
        answers = body -> TAMPER_FLAGGED;

        assertThatThrownBy(() -> demo("--phase", "tampered", "--tampered-value", "68211").run())
                .isInstanceOf(Api.DemoException.class).hasMessageContaining("expected MISMATCH");
    }

    @Test
    void tamperedPhaseFailsWhenTheEditedFigureIsAnswered() {
        verification.put(V2, "MISMATCH");
        answers = body -> PRICE_OK.replace("75790", "68211");

        assertThatThrownBy(() -> demo("--phase", "tampered", "--tampered-value", "68211").run())
                .isInstanceOf(Api.DemoException.class).hasMessageContaining("reached the answer");
    }

    @Test
    void shortensOnlyWhatIsLonger() {
        assertThat(P2Demo.shorten("mem-1", 18)).isEqualTo("mem-1");
        assertThat(P2Demo.shorten("0123456789abcdef", 12)).isEqualTo("0123456789ab…");
    }

    private static void reply(HttpExchange ex, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json");
        ex.sendResponseHeaders(200, bytes.length);
        ex.getResponseBody().write(bytes);
        ex.close();
    }
}
