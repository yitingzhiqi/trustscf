package io.github.yitingzhiqi.trustscf.knowledge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import io.github.yitingzhiqi.trustscf.common.ai.ModelClientException;
import io.github.yitingzhiqi.trustscf.knowledge.document.DocumentRepository;
import io.github.yitingzhiqi.trustscf.knowledge.document.DocumentVersion;
import io.github.yitingzhiqi.trustscf.knowledge.index.Chunk;
import io.github.yitingzhiqi.trustscf.knowledge.index.ChunkBatch;
import io.github.yitingzhiqi.trustscf.knowledge.index.DocumentLead;
import io.github.yitingzhiqi.trustscf.knowledge.index.IndexDispatcher;
import io.github.yitingzhiqi.trustscf.knowledge.index.IndexGenerations;
import io.github.yitingzhiqi.trustscf.knowledge.index.IndexStores;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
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
 * T205 on real Milvus and Elasticsearch (fake embedding and rerank models): BM25 and vector hits are fused and
 * reranked; filters narrow the search; only the latest indexed version is returned, even when a chunk of the
 * superseded version is left behind in both stores; a model outage degrades to BM25; bad requests answer 400.
 * Every search is limited to this test's documents, because the stores are shared with the other test classes.
 */
class SearchIT extends ContainersIT {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Duration WAIT = Duration.ofSeconds(30);

    @LocalServerPort
    int port;

    @Autowired
    FakeModelClient model;

    @Autowired
    DocumentRepository versions;

    @Autowired
    IndexGenerations generations;

    @Autowired
    IndexStores stores;

    private RestClient http;
    private String contract;
    private String policy;

    @BeforeEach
    void setUp() {
        http = RestClient.builder().baseUrl("http://127.0.0.1:" + port)
                .defaultStatusHandler(status -> true, (request, response) -> { })
                .build();
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        contract = "contract-" + suffix;
        policy = "policy-" + suffix;
        model.fail(null);
        model.failRerank(null);
        LEDGER.setDown(false);
    }

    @AfterEach
    void modelBack() {
        model.fail(null);
        model.failRerank(null);
    }

    private static String contract(int price) {
        return """
                # 冷链水果采购合同

                ## 第一条 标的

                - 货物：海南金煌芒
                - 数量：120 吨

                ## 第二条 价格与付款

                - 单价：%d 元/吨
                - 付款期限：验收合格后 30 日内

                ## 第三条 冷链要求

                运输途中厢内温度应保持在 2 至 8 摄氏度，并每五分钟记录一次。

                ## 第四条 争议解决

                - 管辖：合同签订地人民法院
                """.formatted(price);
    }

    private static final String POLICY = """
            # 应收账款融资审批制度

            ## 第一条 审批权限

            单笔融资金额超过 500 万元的，须经风险管理委员会审批。

            ## 第二条 付款核验

            放款前须核验买方的付款承诺与发票真实性。
            """;

    private void importAndIndex(String docId, String type, String content, int version) {
        ResponseEntity<String> r = http.post()
                .uri("/api/knowledge/documents/{doc}/versions?title={t}&type={type}", docId, docId, type)
                .header("Content-Type", "text/markdown; charset=UTF-8")
                .body(content.getBytes(StandardCharsets.UTF_8))
                .retrieve().toEntity(String.class);
        assertThat(r.getStatusCode().value()).isEqualTo(201);
        await().atMost(WAIT).until(() -> JSON.readTree(http.get()
                .uri("/api/knowledge/documents/{d}/versions/{v}/index", docId, version)
                .retrieve().body(String.class)).path("status").asString().equals("INDEXED"));
    }

    private ResponseEntity<String> searchRaw(Map<String, Object> body) {
        return http.post().uri("/api/knowledge/search").header("Content-Type", "application/json")
                .body(body).retrieve().toEntity(String.class);
    }

    private JsonNode search(String query, Object... extra) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("query", query);
        body.put("docIds", List.of(contract, policy));
        for (int i = 0; i < extra.length; i += 2) {
            body.put((String) extra[i], extra[i + 1]);
        }
        ResponseEntity<String> r = searchRaw(body);
        assertThat(r.getStatusCode().value()).as(r.getBody()).isEqualTo(200);
        return JSON.readTree(r.getBody());
    }

    private static List<String> ids(JsonNode result) {
        List<String> ids = new ArrayList<>();
        result.path("hits").forEach(h -> ids.add(h.path("chunkId").asString()));
        return ids;
    }

    // ---- tests -------------------------------------------------------------------------------------

    @Test
    void fusesBothSidesAndReranksWithEverythingT206Needs() {
        String content = contract(8600);
        importAndIndex(contract, "CONTRACT", content, 1);
        importAndIndex(policy, "POLICY", POLICY, 1);

        JsonNode result = search("付款期限是多少天", "topK", 3);

        assertThat(result.path("reranked").asBoolean()).isTrue();
        assertThat(result.path("degraded")).isEmpty();
        assertThat(result.path("hits")).hasSize(3);
        JsonNode first = result.path("hits").get(0);
        assertThat(first.path("docId").asString()).isEqualTo(contract);
        assertThat(first.path("text").asString()).contains("付款期限");
        assertThat(first.path("section").asString()).contains("第二条 价格与付款");
        assertThat(first.path("vectorRank").isNull()).isFalse();
        assertThat(first.path("keywordRank").isNull()).isFalse();
        assertThat(first.path("rerankScore").asDouble()).isPositive();
        assertThat(first.path("rank").asInt()).isEqualTo(1);
        // The passage points back into the original, whose hash is the anchored one.
        assertThat(content.substring(first.path("startOffset").asInt(), first.path("endOffset").asInt()))
                .isEqualTo(first.path("text").asString());
        assertThat(first.path("contentHash").asString())
                .isEqualTo(versions.findVersion(contract, 1).orElseThrow().contentHash());
    }

    @Test
    void filtersNarrowTheSearch() {
        importAndIndex(contract, "CONTRACT", contract(8600), 1);
        importAndIndex(policy, "POLICY", POLICY, 1);

        JsonNode policies = search("付款", "docType", "POLICY");
        assertThat(policies.path("hits")).isNotEmpty();
        assertThat(policies.path("hits")).allSatisfy(h -> assertThat(h.path("docId").asString()).isEqualTo(policy));

        JsonNode onlyContract = search("付款", "docIds", List.of(contract));
        assertThat(onlyContract.path("hits")).isNotEmpty();
        assertThat(onlyContract.path("hits"))
                .allSatisfy(h -> assertThat(h.path("docId").asString()).isEqualTo(contract));
    }

    @Test
    void onlyTheLatestIndexedVersionIsReturnedEvenWithLeftoverChunks() {
        importAndIndex(contract, "CONTRACT", contract(8600), 1);
        DocumentVersion v1 = versions.findVersion(contract, 1).orElseThrow();
        importAndIndex(contract, "CONTRACT", contract(9100), 2);

        // Simulate the ADR-0016 residual race: a v1 chunk written back to both stores after v2 was published.
        Chunk ghost = new Chunk(contract, 1, 99, List.of("冷链水果采购合同", "第二条 价格与付款"), "单价：8600 元/吨，旧版本残留",
                0, "单价：8600 元/吨，旧版本残留".length());
        DocumentLead lead = DocumentLead.of(contract(8600), v1.title(), DocumentLead.DEFAULT_MAX_CHARS);
        float[] vector = FakeModelClient.vector(IndexDispatcher.embeddingInput(v1, ghost, lead), 1024);
        ChunkBatch batch = new ChunkBatch(v1, List.of(ghost), List.of(vector), lead);
        IndexStores.Stores active = stores.of(generations.active());
        active.milvus().upsert(batch);
        active.elasticsearch().upsert(batch);

        JsonNode result = search("单价 8600 元/吨", "topK", 20);

        assertThat(ids(result)).isNotEmpty().allMatch(id -> id.startsWith(contract + ":v2:"));
        assertThat(result.path("staleDropped").asInt()).isGreaterThanOrEqualTo(1);
        assertThat(result.path("hits").get(0).path("text").asString()).contains("9100");
    }

    @Test
    void aModelOutageDegradesToBm25() {
        importAndIndex(contract, "CONTRACT", contract(8600), 1);
        model.fail(ModelClientException.Kind.UNAVAILABLE);

        JsonNode result = search("冷链温度要求");

        assertThat(result.path("reranked").asBoolean()).isFalse();
        assertThat(result.path("degraded").toString()).contains("VECTOR").contains("RERANK")
                .contains("MODEL_UNAVAILABLE");
        assertThat(result.path("hits")).isNotEmpty();
        assertThat(result.path("hits").get(0).path("text").asString()).contains("摄氏度");
        assertThat(result.path("hits").get(0).path("vectorRank").isNull()).isTrue();
    }

    @Test
    void badRequestsAnswer400() {
        assertThat(searchRaw(Map.of("query", " ")).getStatusCode().value()).isEqualTo(400);
        assertThat(searchRaw(Map.of("query", "付款", "topK", 21)).getStatusCode().value()).isEqualTo(400);
        assertThat(searchRaw(Map.of("query", "付款", "docIds", List.of("Bad\""))).getStatusCode().value())
                .isEqualTo(400);
        assertThat(searchRaw(Map.of("query", "长".repeat(501))).getStatusCode().value()).isEqualTo(400);
        Map<String, Object> nullDocId = new LinkedHashMap<>();
        nullDocId.put("query", "付款");
        nullDocId.put("docIds", Arrays.asList(contract, null));
        assertThat(searchRaw(nullDocId).getStatusCode().value()).as("not a 500").isEqualTo(400);
        ResponseEntity<String> ok = searchRaw(Map.of("query", "付款"));
        assertThat(ok.getStatusCode().value()).isEqualTo(200);
        assertThat(JSON.readTree(ok.getBody()).path("hits").size()).isLessThanOrEqualTo(5);
    }
}
