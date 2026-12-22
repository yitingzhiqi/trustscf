package io.github.yitingzhiqi.trustscf.rageval;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.github.yitingzhiqi.trustscf.common.ai.ModelProvider;
import io.github.yitingzhiqi.trustscf.rageval.EvalQuestion.Category;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** The whole run against a fake knowledge service and a fake judge model. */
class RagEvalTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    @TempDir
    Path dir;

    private HttpServer server;
    private Path manifest;

    @BeforeEach
    void setUp() throws IOException {
        manifest = dir.resolve("manifest.json");
        Files.writeString(manifest, """
                {"documents":[
                 {"docId":"policy-cold-chain-0001","version":1,"title":"冷链规定","facts":[
                   {"key":"retention_years","label":"温度记录保存期限","value":"4 年","section":"s"}]},
                 {"docId":"policy-confirmation-0001","version":1,"title":"确权规程","facts":[
                   {"key":"confirm_days","label":"确权时限","value":"6 个工作日","section":"s"}]}]}
                """, StandardCharsets.UTF_8);
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/api/knowledge/search", ex -> {
            String q = body(ex).path("query").asString();
            ObjectNode hit = JSON.createObjectNode().put("rank", 1).put("chunkId", "policy-cold-chain-0001:v1:4")
                    .put("docId", "policy-cold-chain-0001")
                    .put("version", 1).put("text", "- 温度记录保存期限：4 年").put("vectorRank", 2)
                    .put("keywordRank", 1).put("rerankScore", q.contains("温度记录") ? 0.9 : 0.1);
            // A second gold passage further down whose vector rank is better: route ranks take the best of all.
            ObjectNode hit2 = JSON.createObjectNode().put("rank", 2).put("docId", "policy-cold-chain-0001")
                    .put("version", 1).put("text", "温度记录保存期限：4 年（复述）").put("vectorRank", 1)
                    .put("rerankScore", 0.5);
            ObjectNode out = JSON.createObjectNode().put("reranked", true);
            out.putArray("hits").add(hit).add(hit2);
            // Route ranks from the debug output win over the hit's: the gold chunk is 3rd in the vector route.
            ObjectNode debug = out.putObject("debug");
            debug.putArray("vector").add(route(1, "other:v1:0")).add(route(3, "policy-cold-chain-0001:v1:4"));
            debug.putArray("keyword").add(route(1, "policy-cold-chain-0001:v1:4"));
            debug.putArray("fused").add(route(1, "old:v1:0").put("stale", true))
                    .add(route(2, "other:v1:0")).add(route(3, "policy-cold-chain-0001:v1:4"));
            debug.putArray("reranked");
            reply(ex, 200, out);
        });
        server.createContext("/api/knowledge/documents/", ex -> {
            var chunks = JSON.createArrayNode();
            if (ex.getRequestURI().getPath().contains("policy-cold-chain-0001/versions/1/chunks")) {
                chunks.addObject().put("chunkId", "policy-cold-chain-0001:v1:3").put("text", "无关");
                chunks.addObject().put("chunkId", "policy-cold-chain-0001:v1:4").put("text", "- 温度记录保存期限：4 年");
            }
            reply(ex, 200, chunks);
        });
        server.createContext("/api/knowledge/answer", ex -> {
            String q = body(ex).path("question").asString();
            if (q.contains("确权")) {
                reply(ex, 503, JSON.createObjectNode().put("code", "ANSWER_UNAVAILABLE"));
                return;
            }
            ObjectNode out = JSON.createObjectNode();
            if (q.contains("温度记录") || q.contains("诗")) {
                out.put("answered", true).put("answer", q.contains("诗") ? "冷链一路寒 [1]" : "保存 4 年 [1]。");
                out.putArray("citations").addObject().put("number", 1).put("docId", "policy-cold-chain-0001")
                        .put("version", 1).put("section", "s").put("text", "- 温度记录保存期限：4 年");
                out.putArray("warnings").addObject().put("type", "DOCUMENT_NOT_ANCHORED");
            } else {
                out.put("answered", false).put("answer", "无法回答").put("refusalReason", "NO_EVIDENCE");
                out.putArray("citations");
                out.putArray("warnings");
            }
            reply(ex, 200, out);
        });
        server.start();
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    private static ObjectNode route(int rank, String chunkId) {
        return JSON.createObjectNode().put("rank", rank).put("chunkId", chunkId).put("score", 1.0 / rank);
    }

    private static JsonNode body(HttpExchange ex) throws IOException {
        return JSON.readTree(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
    }

    private static void reply(HttpExchange ex, int status, JsonNode body) throws IOException {
        byte[] bytes = JSON.writeValueAsBytes(body);
        ex.getResponseHeaders().add("Content-Type", "application/json");
        ex.sendResponseHeaders(status, bytes.length);
        ex.getResponseBody().write(bytes);
        ex.close();
    }

    private EvalConfig config(String... extra) {
        String[] base = {"--manifest", manifest.toString(), "--out", dir.resolve("out").toString(),
                "--concurrency", "2"};
        String[] all = new String[base.length + extra.length];
        System.arraycopy(base, 0, all, 0, base.length);
        System.arraycopy(extra, 0, all, base.length, extra.length);
        return EvalConfig.parse(all);
    }

    private KnowledgeClient knowledge() {
        return new KnowledgeClient(URI.create("http://localhost:" + server.getAddress().getPort()));
    }

    @Test
    void scoresByRulesAndJudgeAndWritesTheReport() throws IOException {
        var model = new FakeModelClient(r -> r.messages().getFirst().text().contains("诗")
                ? "{\"answer_correct\": false, \"answer_supported\": false, "
                        + "\"citations\": [{\"number\": 1, \"supports\": false}]}"
                : "{\"answer_correct\": true, \"answer_supported\": true, "
                        + "\"citations\": [{\"number\": 1, \"supports\": true}]}");

        List<QuestionResult> results = RagEval.run(config("--judge", "openai"), knowledge(),
                new Judge(model, ModelProvider.OPENAI, 1000), new PrintStream(new ByteArrayOutputStream(), true,
                        StandardCharsets.UTF_8));

        Map<String, QuestionResult> byId = results.stream()
                .collect(java.util.stream.Collectors.toMap(QuestionResult::id, r -> r));
        QuestionResult fact = byId.get("fact:policy-cold-chain-0001:retention_years");
        assertThat(fact.ruleCorrect()).isTrue();
        assertThat(fact.judgeCorrect()).isTrue();
        assertThat(fact.goldRank()).isEqualTo(1);
        assertThat(fact.goldVectorRank()).isEqualTo(3);
        assertThat(fact.goldKeywordRank()).isEqualTo(1);
        // The stale fused hit does not count.
        assertThat(fact.goldFusedRank()).isEqualTo(2);
        assertThat(fact.citesExpected()).isTrue();
        assertThat(fact.topRerankScore()).isEqualTo(0.9);
        assertThat(fact.warnings()).containsExactly("DOCUMENT_NOT_ANCHORED");

        QuestionResult down = byId.get("fact:policy-confirmation-0001:confirm_days");
        assertThat(down.error()).contains("503").contains("ANSWER_UNAVAILABLE");
        assertThat(down.ruleCorrect()).isFalse();
        assertThat(down.judgeCorrect()).as("no verdict for a failed call").isNull();

        QuestionResult poem = results.stream().filter(r -> r.question().contains("诗")).findFirst().orElseThrow();
        assertThat(poem.category()).isEqualTo(Category.UNANSWERABLE);
        assertThat(poem.ruleCorrect()).isFalse();
        assertThat(poem.judgeCorrect()).isFalse();
        assertThat(poem.judge().citationSupport()).containsEntry(1, false);

        QuestionResult refused = byId.get("none:01");
        assertThat(refused.ruleCorrect()).isTrue();
        assertThat(refused.judgeCorrect()).as("a refusal is graded without a call").isTrue();
        assertThat(refused.judge()).isNull();
        assertThat(model.requests).as("only the two answered questions reach the judge").hasSize(2);

        Path out = dir.resolve("out");
        assertThat(out.resolve("questions.json")).exists();
        assertThat(JSON.readTree(Files.readString(out.resolve("results.json")))).hasSize(results.size());
        JsonNode summary = JSON.readTree(Files.readString(out.resolve("summary.json")));
        // The confirmation fact and the unanswerable question about confirmation both hit the fake 503.
        assertThat(summary.path("summary").path("errors").asInt()).isEqualTo(2);
        assertThat(summary.path("summary").path("citationSupport").asDouble()).isEqualTo(0.5);
        assertThat(summary.path("calibration")).hasSize(Report.THRESHOLDS.length);
        assertThat(Files.readString(out.resolve("report.md"))).contains("OPENAI").contains("`none:14`");
    }

    @Test
    void withoutAJudgeNoModelIsCalled() throws IOException {
        List<QuestionResult> results = RagEval.run(config(), knowledge(), null,
                new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8));

        assertThat(results).allMatch(r -> r.judgeCorrect() == null && r.judge() == null);
        assertThat(Files.readString(dir.resolve("out/report.md"))).contains("只做规则判分");
    }

    @Test
    void questionsOnlyWritesTheSetWithoutCallingKnowledge() throws IOException {
        server.stop(0);

        List<QuestionResult> results = RagEval.run(config("--questions-only"), knowledge(), null,
                new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8));

        assertThat(results).isEmpty();
        assertThat(JSON.readTree(Files.readString(dir.resolve("out/questions.json")))).hasSize(2 + 15);
    }

    @Test
    void unreachableKnowledgeOrMissingManifestStopTheRun() {
        server.stop(0);
        var quiet = new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8);

        assertThatThrownBy(() -> RagEval.run(config(), knowledge(), null, quiet))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("not reachable");
        assertThatThrownBy(() -> RagEval.run(EvalConfig.parse(new String[] {"--manifest",
                dir.resolve("missing.json").toString()}), knowledge(), null, quiet))
                .hasMessageContaining("manifest not found");
    }

    @Test
    void theHardSetAloneNeedsTheDefaultData() {
        var quiet = new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8);

        assertThatThrownBy(() -> RagEval.run(config("--set", "hard"), knowledge(), null, quiet))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("seed 42");
    }

    @Test
    void aHardQuestionIsFoundOnlyWhenAllItsEvidenceIs() {
        var doc = new EvalQuestion.DocRef("policy-cold-chain-0001", 1);
        var found = new EvalQuestion.Evidence(doc, "温度记录保存期限：4 年");
        var elsewhere = new EvalQuestion.Evidence(doc, "无关");
        var wrong = new EvalQuestion.Evidence(doc, "没有这句话");
        Evaluator evaluator = new Evaluator(knowledge(), null, 20);

        QuestionResult one = evaluator.evaluate(hard(found));
        assertThat(one.goldRank()).isEqualTo(one.evidenceRanks().getFirst()).isPositive();
        assertThat(one.goldVectorRank()).isEqualTo(3);
        assertThat(one.goldFusedRank()).as("stale hits are not counted").isEqualTo(2);
        assertThat(one.ruleCorrect()).isTrue();

        QuestionResult half = evaluator.evaluate(hard(found, elsewhere));
        assertThat(half.goldRank()).isNull();
        assertThat(half.evidenceRanks()).hasSize(2).contains(0);

        assertThat(evaluator.evaluate(hard(found, wrong)).error()).isEqualTo("evidence not in the document");
    }

    private static EvalQuestion hard(EvalQuestion.Evidence... evidence) {
        return new EvalQuestion("h", Category.MULTI_HOP, "温度记录留几年？", "4 年", List.of("4年"),
                List.of(evidence[0].doc()), List.of(evidence));
    }
}
