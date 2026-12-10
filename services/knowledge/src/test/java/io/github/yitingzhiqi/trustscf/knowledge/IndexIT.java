package io.github.yitingzhiqi.trustscf.knowledge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import io.github.yitingzhiqi.trustscf.common.ai.ModelClientException;
import io.github.yitingzhiqi.trustscf.knowledge.document.DocumentRepository;
import io.github.yitingzhiqi.trustscf.knowledge.index.Chunk;
import io.github.yitingzhiqi.trustscf.knowledge.index.DocumentLead;
import io.github.yitingzhiqi.trustscf.knowledge.index.IndexDispatcher;
import io.github.yitingzhiqi.trustscf.knowledge.index.IndexProperties;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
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
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * T204 on real Milvus 2.6 and Elasticsearch 9.5 (with the fake embedding model): a new version is chunked,
 * embedded and written to both stores; the chunks are findable by BM25 and by vector; a replay does not index
 * again; a newer version replaces the older one in both stores; a model outage waits and catches up; an
 * original altered in S3 before indexing is never indexed.
 */
class IndexIT extends ContainersIT {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Duration WAIT = Duration.ofSeconds(30);

    @LocalServerPort
    int port;

    @Autowired
    FakeModelClient model;

    @Autowired
    IndexProperties properties;

    @Autowired
    DocumentRepository versions;

    @Autowired
    S3Client s3;

    private RestClient http;
    private RestClient milvus;
    private RestClient elasticsearch;
    private String docId;

    @BeforeEach
    void setUp() {
        http = RestClient.builder().baseUrl("http://127.0.0.1:" + port)
                .defaultStatusHandler(status -> true, (request, response) -> { })
                .build();
        milvus = RestClient.builder().baseUrl(properties.milvus().url()).build();
        elasticsearch = RestClient.builder().baseUrl(properties.elasticsearch().url())
                .defaultHeaders(h -> h.setBasicAuth(properties.elasticsearch().username(),
                        properties.elasticsearch().password()))
                .build();
        docId = "contract-" + UUID.randomUUID().toString().substring(0, 8);
        model.fail(null);
        LEDGER.setDown(false);
    }

    @AfterEach
    void modelBack() {
        model.fail(null);
    }

    // ---- helpers ---------------------------------------------------------------------------------

    /** A contract with enough sections and text for several chunks; {@code price} varies between versions. */
    private static String contract(int price) {
        StringBuilder md = new StringBuilder("# 冷链水果采购合同\n\n> 合成数据，仅用于 TrustSCF 演示。\n\n");
        md.append("## 第一条 标的\n\n- 货物：海南金煌芒\n- 数量：120 吨\n\n");
        md.append("## 第二条 价格与付款\n\n- 单价：").append(price).append(" 元/吨\n- 付款期限：验收合格后 30 日内\n\n");
        md.append("## 第三条 冷链要求\n\n");
        for (int i = 1; i <= 12; i++) {
            md.append("第").append(i).append("段运输途中厢内温度应保持在 2 至 8 摄氏度，并每五分钟记录一次。");
        }
        md.append("\n\n## 第四条 争议解决\n\n- 管辖：合同签订地人民法院\n");
        return md.toString();
    }

    private ResponseEntity<String> post(String content) {
        return http.post().uri("/api/knowledge/documents/{doc}/versions?title={t}&type=CONTRACT", docId, "冷链水果采购合同")
                .header("Content-Type", "text/markdown; charset=UTF-8")
                .body(content.getBytes(StandardCharsets.UTF_8))
                .retrieve().toEntity(String.class);
    }

    private JsonNode index(int version) {
        return JSON.readTree(http.get().uri("/api/knowledge/documents/{d}/versions/{v}/index", docId, version)
                .retrieve().body(String.class));
    }

    private JsonNode awaitIndex(int version, String status) {
        await().atMost(WAIT).until(() -> index(version).path("status").asString().equals(status));
        return index(version);
    }

    private List<JsonNode> chunks(int version) {
        JsonNode array = JSON.readTree(http.get().uri("/api/knowledge/documents/{d}/versions/{v}/chunks", docId, version)
                .retrieve().body(String.class));
        List<JsonNode> list = new ArrayList<>();
        array.forEach(list::add);
        return list;
    }

    /** Chunk ids of this document in Milvus. */
    private List<String> milvusIds() {
        JsonNode answer = milvus.post().uri("/v2/vectordb/entities/query")
                .body(Map.of("collectionName", properties.vectorCollectionName(), "filter",
                        "doc_id == \"" + docId + "\"", "outputFields", List.of("chunk_id"), "limit", 100))
                .retrieve().body(JsonNode.class);
        assertThat(answer.path("code").asInt()).isZero();
        List<String> ids = new ArrayList<>();
        answer.path("data").forEach(n -> ids.add(n.path("chunk_id").asString()));
        return ids.stream().sorted().toList();
    }

    /** Chunk ids of this document in Elasticsearch matching a query (all of them when {@code text} is null). */
    private List<String> esIds(String text) {
        Map<String, Object> must = text == null ? Map.of("match_all", Map.of()) : Map.of("match", Map.of("text", text));
        JsonNode answer = elasticsearch.post().uri("/{index}/_search", properties.keywordIndexName())
                .body(Map.of("size", 100, "query", Map.of("bool", Map.of("must", must, "filter",
                        Map.of("term", Map.of("doc_id", docId))))))
                .retrieve().body(JsonNode.class);
        List<String> ids = new ArrayList<>();
        answer.path("hits").path("hits").forEach(n -> ids.add(n.path("_id").asString()));
        return ids;
    }

    private static String error(JsonNode state) {
        JsonNode error = state.path("error");
        return error.isString() ? error.asString() : null;
    }

    private static List<String> ids(List<JsonNode> chunks) {
        return chunks.stream().map(c -> c.path("chunkId").asString()).sorted().toList();
    }

    // ---- tests -------------------------------------------------------------------------------------

    @Test
    void aNewVersionIsChunkedEmbeddedAndSearchableInBothStores() {
        String content = contract(8600);
        assertThat(post(content).getStatusCode().value()).isEqualTo(201);

        JsonNode state = awaitIndex(1, "INDEXED");
        List<JsonNode> chunks = chunks(1);
        assertThat(chunks).hasSizeGreaterThan(4);
        assertThat(state.path("chunks").asInt()).isEqualTo(chunks.size());
        assertThat(state.path("error").isNull()).isTrue();
        for (JsonNode c : chunks) {
            assertThat(content.substring(c.path("startOffset").asInt(), c.path("endOffset").asInt()))
                    .isEqualTo(c.path("text").asString());
            assertThat(c.path("text").asString().length()).isLessThanOrEqualTo(500);
        }

        assertThat(milvusIds()).isEqualTo(ids(chunks));
        assertThat(esIds(null)).hasSameElementsAs(ids(chunks));

        // BM25 with the cjk analyzer finds the clause by its Chinese wording.
        JsonNode payment = chunks.stream().filter(c -> c.path("text").asString().contains("付款期限")).findFirst()
                .orElseThrow();
        assertThat(esIds("付款期限").getFirst()).isEqualTo(payment.path("chunkId").asString());
        assertThat(payment.path("sectionPath").get(1).asString()).isEqualTo("第二条 价格与付款");

        // The vector stored under the chunk id is the embedding of that chunk.
        var version = versions.findVersion(docId, 1).orElseThrow();
        Chunk chunk = new Chunk(docId, 1, payment.path("seq").asInt(),
                List.of(payment.path("sectionPath").get(0).asString(), payment.path("sectionPath").get(1).asString()),
                payment.path("text").asString(), payment.path("startOffset").asInt(), payment.path("endOffset").asInt());
        DocumentLead lead = DocumentLead.of(content, version.title(), DocumentLead.DEFAULT_MAX_CHARS);
        assertThat(lead.isEmpty()).isFalse();
        float[] query = FakeModelClient.vector(IndexDispatcher.embeddingInput(version, chunk, lead), 1024);
        JsonNode hits = milvus.post().uri("/v2/vectordb/entities/search")
                .body(Map.of("collectionName", properties.vectorCollectionName(), "data", List.of(query),
                        "annsField", "vector", "limit", 1, "filter", "doc_id == \"" + docId + "\"",
                        "outputFields", List.of("chunk_id")))
                .retrieve().body(JsonNode.class);
        assertThat(hits.path("data").get(0).path("chunk_id").asString()).isEqualTo(payment.path("chunkId").asString());
        assertThat(hits.path("data").get(0).path("distance").asDouble()).isGreaterThan(0.999);
    }

    @Test
    void replayingTheSameBytesDoesNotIndexAgain() throws InterruptedException {
        post(contract(1));
        JsonNode first = awaitIndex(1, "INDEXED");

        assertThat(post(contract(1)).getStatusCode().value()).isEqualTo(200);
        Thread.sleep(1000); // several indexer runs

        JsonNode after = index(1);
        assertThat(after.path("attempts").asInt()).isEqualTo(1);
        assertThat(after.path("indexedAt").asString()).isEqualTo(first.path("indexedAt").asString());
        assertThat(milvusIds()).hasSize(first.path("chunks").asInt());
    }

    @Test
    void aNewerVersionReplacesTheOlderOneInBothStores() {
        post(contract(8600));
        awaitIndex(1, "INDEXED");
        assertThat(esIds("8600")).hasSize(1);

        assertThat(post(contract(9100)).getStatusCode().value()).isEqualTo(201);
        awaitIndex(2, "INDEXED");

        assertThat(index(1).path("status").asString()).isEqualTo("SUPERSEDED");
        assertThat(milvusIds()).isEqualTo(ids(chunks(2))).allMatch(id -> id.startsWith(docId + ":v2:"));
        assertThat(esIds(null)).hasSameElementsAs(ids(chunks(2)));
        assertThat(esIds("8600")).as("the old price is no longer searchable").isEmpty();
        assertThat(esIds("9100")).hasSize(1);
    }

    @Test
    void theIndexedVersionStaysSearchableUntilItsReplacementIsIndexed() {
        post(contract(8600));
        awaitIndex(1, "INDEXED");

        model.fail(ModelClientException.Kind.UNAVAILABLE);
        assertThat(post(contract(9100)).getStatusCode().value()).isEqualTo(201);
        await().atMost(WAIT).until(() -> "MODEL_UNAVAILABLE".equals(error(index(2))));

        assertThat(index(1).path("status").asString()).isEqualTo("INDEXED");
        assertThat(esIds("8600")).as("v1 still answers while v2 waits").hasSize(1);
        assertThat(milvusIds()).isEqualTo(ids(chunks(1)));

        model.fail(null);
        awaitIndex(2, "INDEXED");
        assertThat(index(1).path("status").asString()).isEqualTo("SUPERSEDED");
        assertThat(milvusIds()).isEqualTo(ids(chunks(2)));
    }

    @Test
    void aModelOutageKeepsTheVersionPendingUntilTheModelIsBack() {
        model.fail(ModelClientException.Kind.UNAVAILABLE);
        assertThat(post(contract(2)).getStatusCode().value()).isEqualTo(201);

        await().atMost(WAIT).until(() -> "MODEL_UNAVAILABLE".equals(error(index(1))));
        assertThat(index(1).path("status").asString()).isEqualTo("PENDING");
        assertThat(milvusIds()).isEmpty();

        model.fail(null);
        JsonNode state = awaitIndex(1, "INDEXED");
        assertThat(state.path("attempts").asInt()).isGreaterThan(1);
        assertThat(milvusIds()).hasSize(state.path("chunks").asInt());
    }

    @Test
    void anOriginalAlteredBeforeIndexingIsNeverIndexed() {
        model.fail(ModelClientException.Kind.UNAVAILABLE);
        post(contract(3));
        await().atMost(WAIT).until(() -> "MODEL_UNAVAILABLE".equals(error(index(1))));

        String objectKey = versions.findVersion(docId, 1).orElseThrow().objectKey();
        s3.putObject(b -> b.bucket("trustscf-knowledge").key(objectKey),
                RequestBody.fromString(contract(1), StandardCharsets.UTF_8));
        model.fail(null);

        JsonNode state = awaitIndex(1, "FAILED");
        assertThat(state.path("error").asString()).isEqualTo("CONTENT_MISMATCH");
        assertThat(milvusIds()).isEmpty();
        assertThat(esIds(null)).isEmpty();
    }

    @Test
    void indexStateOfAnUnknownVersionIs404() {
        var response = http.get().uri("/api/knowledge/documents/{d}/versions/9/index", docId).retrieve()
                .toEntity(String.class);
        assertThat(response.getStatusCode().value()).isEqualTo(404);
        assertThat(JSON.readTree(response.getBody()).path("code").asString()).isEqualTo("KNOWLEDGE.VERSION_NOT_FOUND");
    }
}
