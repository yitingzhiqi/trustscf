package io.github.yitingzhiqi.trustscf.knowledge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import io.github.yitingzhiqi.trustscf.common.ai.ModelClientException;
import io.github.yitingzhiqi.trustscf.knowledge.document.DocumentRepository;
import io.github.yitingzhiqi.trustscf.knowledge.storage.ObjectStore;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * T206 on real MySQL, SeaweedFS, Milvus and Elasticsearch (fake models, fake ledger): an answer cites passages
 * that point back into the anchored original; a document changed in the bucket after import is left out and
 * reported; one not on chain yet is used but marked; unrelated questions are refused without the chat model; ledger
 * and model outages answer 503; bad requests 400. Every question is limited to this test's documents.
 */
class AnswerIT extends ContainersIT {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Duration WAIT = Duration.ofSeconds(30);

    private static final String CONTRACT = """
            # 冷链水果采购合同

            ## 第二条 价格与付款

            - 单价：8600 元/吨
            - 付款期限：验收合格后 30 日内

            ## 第三条 冷链要求

            运输途中厢内温度应保持在 2 至 8 摄氏度，并每五分钟记录一次。
            """;

    private static final String POLICY = """
            # 应收账款融资审批制度

            ## 第一条 审批权限

            单笔融资金额超过 500 万元的，须经风险管理委员会审批。
            """;

    @LocalServerPort
    int port;

    @Autowired
    FakeModelClient model;

    @Autowired
    DocumentRepository versions;

    @Autowired
    ObjectStore store;

    private RestClient http;
    private String contract;
    private String policy;

    @BeforeEach
    void setUp() {
        http = RestClient.builder().baseUrl("http://127.0.0.1:" + port)
                .defaultStatusHandler(status -> true, (request, response) -> { })
                .build();
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        contract = "qa-contract-" + suffix;
        policy = "qa-policy-" + suffix;
        model.fail(null);
        model.failRerank(null);
        LEDGER.setDown(false);
        importIndexAndAnchor(contract, "CONTRACT", CONTRACT);
        importIndexAndAnchor(policy, "POLICY", POLICY);
    }

    @AfterEach
    void back() {
        model.fail(null);
        LEDGER.setDown(false);
    }

    private void importIndexAndAnchor(String docId, String type, String content) {
        ResponseEntity<String> r = http.post()
                .uri("/api/knowledge/documents/{doc}/versions?title={t}&type={type}", docId, docId, type)
                .header("Content-Type", "text/markdown; charset=UTF-8")
                .body(content.getBytes(StandardCharsets.UTF_8))
                .retrieve().toEntity(String.class);
        assertThat(r.getStatusCode().value()).isEqualTo(201);
        await().atMost(WAIT).until(() -> JSON.readTree(http.get()
                .uri("/api/knowledge/documents/{d}/versions/1/index", docId)
                .retrieve().body(String.class)).path("status").asString().equals("INDEXED"));
        await().atMost(WAIT).until(() -> LEDGER.anchored("DOC:" + docId + ":v1") != null);
    }

    private ResponseEntity<String> askRaw(Map<String, Object> body) {
        return http.post().uri("/api/knowledge/answer").header("Content-Type", "application/json")
                .body(body).retrieve().toEntity(String.class);
    }

    private JsonNode ask(String question, String... docIds) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("question", question);
        body.put("docIds", docIds.length == 0 ? List.of(contract, policy) : List.of(docIds));
        ResponseEntity<String> r = askRaw(body);
        assertThat(r.getStatusCode().value()).as(r.getBody()).isEqualTo(200);
        return JSON.readTree(r.getBody());
    }

    private static List<String> warningTypes(JsonNode result) {
        return result.path("warnings").valueStream().map(w -> w.path("type").asString()).toList();
    }

    // ---- tests -------------------------------------------------------------------------------------

    @Test
    void answersWithVerifiedCitationsThatPointIntoTheAnchoredOriginal() {
        JsonNode r = ask("付款期限是验收合格后多少日内");

        assertThat(r.path("answered").asBoolean()).as(r.toString()).isTrue();
        assertThat(r.path("refusalReason").isNull()).isTrue();
        assertThat(r.path("answer").asString()).endsWith("[1]");
        assertThat(r.path("warnings")).isEmpty();
        JsonNode c = r.path("citations").get(0);
        assertThat(r.path("citations")).hasSize(1);
        assertThat(c.path("number").asInt()).isEqualTo(1);
        assertThat(c.path("docId").asString()).isEqualTo(contract);
        assertThat(c.path("verification").asString()).isEqualTo("VERIFIED");
        assertThat(c.path("section").asString()).contains("第二条 价格与付款");
        assertThat(c.path("text").asString()).contains("付款期限");
        assertThat(CONTRACT.substring(c.path("startOffset").asInt(), c.path("endOffset").asInt()))
                .isEqualTo(c.path("text").asString());
        assertThat(c.path("contentHash").asString())
                .isEqualTo(versions.findVersion(contract, 1).orElseThrow().contentHash())
                .isEqualTo(LEDGER.anchored("DOC:" + contract + ":v1"));
        assertThat(model.lastChat().system()).contains("NO_ANSWER");
    }

    @Test
    void theAnswerArrivesWhileTheModelIsStillBusy() throws Exception {
        String question = "付款期限是验收合格后多少日内";
        var body = Map.of("question", question, "docIds", List.of(contract));
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/knowledge/answer/stream"))
                .timeout(WAIT).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body))).build();
        var gate = new CountDownLatch(1);
        model.holdStream(gate);
        try (var client = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).build();
                var in = new BufferedReader(new InputStreamReader(
                        client.send(request, HttpResponse.BodyHandlers.ofInputStream()).body(),
                        StandardCharsets.UTF_8))) {
            assertThat(in.readLine()).isEqualTo("event: delta");
            String text = JSON.readTree(in.readLine().substring("data: ".length())).path("text").asString();
            // The model's call has not returned: this can only have come through piece by piece.
            assertThat(gate.getCount()).isEqualTo(1);
            assertThat(text).endsWith("[1]");
            gate.countDown();

            assertThat(in.readLine()).isEmpty();
            assertThat(in.readLine()).isEqualTo("event: result");
            JsonNode result = JSON.readTree(in.readLine().substring("data: ".length()));
            assertThat(result.path("answer").asString()).isEqualTo(text);
            assertThat(result).isEqualTo(ask(question, contract));
        } finally {
            gate.countDown();
            model.holdStream(null);
        }
    }

    @Test
    void aDocumentChangedInTheBucketIsLeftOutAndReported() {
        String key = versions.findVersion(contract, 1).orElseThrow().objectKey();
        store.put(key, CONTRACT.replace("30 日", "90 日").getBytes(StandardCharsets.UTF_8), "text/markdown");
        int chats = model.chatCalls();

        JsonNode onlyContract = ask("付款期限是验收合格后多少日内", contract);

        assertThat(onlyContract.path("answered").asBoolean()).isFalse();
        assertThat(onlyContract.path("refusalReason").asString()).isEqualTo("EVIDENCE_REJECTED");
        assertThat(onlyContract.path("citations")).isEmpty();
        assertThat(warningTypes(onlyContract)).containsExactly("DOCUMENT_TAMPERED");
        assertThat(onlyContract.path("warnings").get(0).path("docId").asString()).isEqualTo(contract);
        assertThat(model.chatCalls()).as("the model is not asked").isEqualTo(chats);

        // With the untouched policy also in scope, the policy still answers and the tampering is reported.
        JsonNode both = ask("单笔融资金额超过多少须经风险管理委员会审批");
        assertThat(both.path("answered").asBoolean()).isTrue();
        assertThat(both.path("citations").get(0).path("docId").asString()).isEqualTo(policy);
        assertThat(warningTypes(both)).contains("DOCUMENT_TAMPERED");
        assertThat(model.lastChat().messages().getLast().text()).doesNotContain("90 日").doesNotContain("30 日");
    }

    @Test
    void aDocumentNotOnChainYetIsUsedButMarked() {
        LEDGER.forget("DOC:" + policy + ":v1");

        JsonNode r = ask("单笔融资金额超过多少须经风险管理委员会审批", policy);

        assertThat(r.path("answered").asBoolean()).isTrue();
        assertThat(r.path("citations").get(0).path("verification").asString()).isEqualTo("NOT_ANCHORED");
        assertThat(warningTypes(r)).containsExactly("DOCUMENT_NOT_ANCHORED");
    }

    @Test
    void unrelatedQuestionsAreRefusedWithoutTheChatModel() {
        int chats = model.chatCalls();

        JsonNode r = ask("明天北京的天气怎么样");

        assertThat(r.path("answered").asBoolean()).isFalse();
        assertThat(r.path("refusalReason").asString()).isEqualTo("NO_EVIDENCE");
        assertThat(r.path("answer").asString()).isEqualTo("根据现有资料无法回答该问题。");
        assertThat(model.chatCalls()).isEqualTo(chats);
    }

    @Test
    void outagesAnswer503AndBadRequests400() {
        LEDGER.setDown(true);
        ResponseEntity<String> ledgerDown = askRaw(Map.of("question", "付款期限是验收合格后多少日内",
                "docIds", List.of(contract)));
        assertThat(ledgerDown.getStatusCode().value()).isEqualTo(503);
        assertThat(ledgerDown.getBody()).contains("KNOWLEDGE.LEDGER_UNAVAILABLE");
        LEDGER.setDown(false);

        model.fail(ModelClientException.Kind.UNAVAILABLE);
        ResponseEntity<String> modelDown = askRaw(Map.of("question", "付款期限是验收合格后多少日内",
                "docIds", List.of(contract)));
        assertThat(modelDown.getStatusCode().value()).isEqualTo(503);
        assertThat(modelDown.getBody()).contains("KNOWLEDGE.ANSWER_UNAVAILABLE").doesNotContain("simulated");
        model.fail(null);

        assertThat(askRaw(Map.of("question", " ")).getStatusCode().value()).isEqualTo(400);
        assertThat(askRaw(Map.of("question", "长".repeat(501))).getStatusCode().value()).isEqualTo(400);
        assertThat(askRaw(Map.of("question", "付款", "docIds", List.of("Bad Id"))).getStatusCode().value())
                .isEqualTo(400);
    }
}
