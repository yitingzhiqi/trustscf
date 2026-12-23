package io.github.yitingzhiqi.trustscf.knowledge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import io.github.yitingzhiqi.trustscf.common.ai.ModelClientException;
import io.github.yitingzhiqi.trustscf.common.ai.ModelProvider;
import io.github.yitingzhiqi.trustscf.knowledge.document.DocumentRepository;
import io.github.yitingzhiqi.trustscf.knowledge.index.GenerationStatus;
import io.github.yitingzhiqi.trustscf.knowledge.index.IndexDispatcher;
import io.github.yitingzhiqi.trustscf.knowledge.index.IndexGeneration;
import io.github.yitingzhiqi.trustscf.knowledge.index.IndexGenerationRepository;
import io.github.yitingzhiqi.trustscf.knowledge.index.IndexGenerations;
import io.github.yitingzhiqi.trustscf.knowledge.index.IndexProperties;
import io.github.yitingzhiqi.trustscf.knowledge.index.IndexRepository;
import io.github.yitingzhiqi.trustscf.knowledge.index.IndexStores;
import io.github.yitingzhiqi.trustscf.knowledge.index.IndexTarget;
import io.github.yitingzhiqi.trustscf.knowledge.index.ModelPauses;
import io.github.yitingzhiqi.trustscf.knowledge.index.VectorSide;
import io.github.yitingzhiqi.trustscf.knowledge.search.SearchFilter;
import io.github.yitingzhiqi.trustscf.knowledge.storage.ObjectStore;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionOperations;
import org.springframework.web.client.RestClient;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * T617 on real MySQL, Milvus and Elasticsearch (fake embedding model): an index built with 160-character chunks is
 * rebuilt with the configured 500, searches switch, new documents reach both, and the rollback loses nothing.
 * The other test classes share the stores, so every test ends with generation 1 active, alone and unchanged.
 */
class IndexRebuildIT extends ContainersIT {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Duration WAIT = Duration.ofSeconds(60);
    private static final String OPS = "/api/knowledge/ops/index";
    private static final int OLD_MAX_CHARS = 160;

    @LocalServerPort
    int port;

    @Autowired
    FakeModelClient model;

    @Autowired
    IndexProperties properties;

    @Autowired
    IndexGenerations generations;

    @Autowired
    IndexRepository index;

    @Autowired
    IndexGenerationRepository generationRows;

    @Autowired
    DocumentRepository versions;

    @Autowired
    ObjectStore originals;

    @Autowired
    IndexStores stores;

    @Autowired
    TransactionOperations transactions;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    S3Client s3;

    private RestClient http;
    private RestClient milvus;
    private RestClient elasticsearch;
    private String docId;

    @BeforeEach
    void anIndexBuiltWithOtherSettings() {
        http = RestClient.builder().baseUrl("http://127.0.0.1:" + port)
                .defaultHeader("X-Caller-Id", "ops-1").defaultHeader("X-Caller-Roles", "OPERATOR")
                .defaultStatusHandler(status -> true, (request, response) -> { })
                .build();
        milvus = RestClient.builder().baseUrl(properties.milvus().url()).build();
        elasticsearch = RestClient.builder().baseUrl(properties.elasticsearch().url())
                .defaultHeaders(h -> h.setBasicAuth(properties.elasticsearch().username(),
                        properties.elasticsearch().password()))
                .defaultStatusHandler(status -> true, (request, response) -> { })
                .build();
        docId = "rebuild-" + UUID.randomUUID().toString().substring(0, 8);
        model.fail(null);
        LEDGER.setDown(false);
        assertThat(generations.active().id()).isEqualTo(1);
        // Some of the other classes' documents were tampered with on purpose and could never be rebuilt.
        jdbc.sql("DELETE FROM kn_document_version").update();
        jdbc.sql("DELETE FROM kn_index_state").update();
        firstGenerationMaxChars(OLD_MAX_CHARS);
    }

    @AfterEach
    void backToGenerationOneAlone() {
        model.holdEmbeddings(null);
        model.fail(null);
        model.failEmbeddings(ModelProvider.QWEN, null);
        model.failEmbeddings(ModelProvider.OPENAI, null);
        for (JsonNode g : status().path("generations")) {
            if (g.path("index").path("generation").asInt() == 1) {
                await().atMost(WAIT).until(() -> behind(1) == 0);
                assertThat(call(HttpMethod.POST, "/generations/1/activate").getStatusCode().value()).isEqualTo(200);
            }
        }
        for (JsonNode g : status().path("generations")) {
            if (g.path("index").path("status").asString().equals("STANDBY")) {
                dropAndAwait(g.path("index").path("generation").asInt());
            }
        }
        firstGenerationMaxChars(properties.chunking().maxChars());
    }

    private void firstGenerationMaxChars(int maxChars) {
        jdbc.sql("UPDATE kn_index_generation SET max_chars = :max WHERE id = 1").param("max", maxChars).update();
    }

    // ---- helpers ---------------------------------------------------------------------------------

    /** One section of about 350 characters: one chunk with the configured size, several with the old one. */
    private static String contract(int price) {
        StringBuilder md = new StringBuilder("# 冷链水果采购合同\n\n## 第一条 价格与冷链\n\n单价：").append(price).append(" 元/吨。");
        for (int i = 1; i <= 10; i++) {
            md.append("第").append(i).append("段运输途中厢内温度应保持在 2 至 8 摄氏度，并每五分钟记录一次。");
        }
        return md.append('\n').toString();
    }

    private void post(String doc, String content) {
        var response = http.post().uri("/api/knowledge/documents/{doc}/versions?title={t}&type=CONTRACT", doc, "采购合同")
                .header("Content-Type", "text/markdown; charset=UTF-8")
                .body(content.getBytes(StandardCharsets.UTF_8)).retrieve().toEntity(String.class);
        assertThat(response.getStatusCode().value()).isEqualTo(201);
    }

    private void awaitIndexed(int generation, String doc, int version) {
        await().atMost(WAIT).until(() -> index.find(generation, doc, version).orElseThrow().status().name()
                .equals("INDEXED"));
    }

    private String statusIn(int generation, String doc, int version) {
        return index.find(generation, doc, version).orElseThrow().status().name();
    }

    private ResponseEntity<String> call(HttpMethod method, String path) {
        return http.method(method).uri(OPS + path).retrieve().toEntity(String.class);
    }

    private JsonNode status() {
        return JSON.readTree(call(HttpMethod.GET, "").getBody());
    }

    private JsonNode generation(int id) {
        for (JsonNode g : status().path("generations")) {
            if (g.path("index").path("generation").asInt() == id) {
                return g;
            }
        }
        throw new AssertionError("no generation " + id);
    }

    private int behind(int generation) {
        return generation(generation).path("behindCount").asInt();
    }

    private int startRebuild() {
        JsonNode answer = JSON.readTree(call(HttpMethod.POST, "/rebuild").getBody());
        assertThat(answer.path("outcome").asString()).isEqualTo("STARTED");
        return answer.path("index").path("generation").asInt();
    }

    private void activate(int generation) {
        var response = call(HttpMethod.POST, "/generations/" + generation + "/activate");
        assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(200);
    }

    private void dropAndAwait(int generation) {
        assertThat(call(HttpMethod.DELETE, "/generations/" + generation).getStatusCode().value()).isEqualTo(200);
        await().atMost(WAIT).until(() -> generation(generation).path("index").path("status").asString()
                .equals("DROPPED"));
    }

    private JsonNode search(String query) {
        var response = http.post().uri("/api/knowledge/search").header("Content-Type", "application/json")
                .body(Map.of("query", query, "topK", 20, "docIds", List.of(docId))).retrieve().toEntity(String.class);
        assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(200);
        JsonNode result = JSON.readTree(response.getBody());
        assertThat(result.path("degraded")).isEmpty();
        return result;
    }

    private List<String> hitIds() {
        List<String> ids = new ArrayList<>();
        search("运输途中温度").path("hits").forEach(h -> ids.add(h.path("chunkId").asString()));
        return ids.stream().sorted().toList();
    }

    private boolean collectionExists(String name) {
        return milvus.post().uri("/v2/vectordb/collections/has").body(Map.of("collectionName", name)).retrieve()
                .body(JsonNode.class).path("data").path("has").asBoolean();
    }

    private boolean indexExists(String name) {
        return elasticsearch.get().uri("/{index}", name).retrieve().toBodilessEntity().getStatusCode().value() == 200;
    }

    // ---- tests -------------------------------------------------------------------------------------

    @Test
    void rebuildsNextToTheRunningIndexSwitchesAndRollsBackWithoutLosingNewDocuments() {
        post(docId, contract(8600));
        awaitIndexed(1, docId, 1);
        List<String> oldChunks = hitIds();
        assertThat(oldChunks).as("160-character chunks").hasSizeGreaterThan(2);
        assertThat(status().path("upToDate").asBoolean()).isFalse();

        // Build: the running index answers as before.
        int next = startRebuild();
        await().atMost(WAIT).until(() -> behind(next) == 0);
        assertThat(hitIds()).as("not switched yet").isEqualTo(oldChunks);

        // Switch: the same document now comes back in the configured chunk size.
        activate(next);
        assertThat(status().path("upToDate").asBoolean()).isTrue();
        assertThat(hitIds()).containsExactly(docId + ":v1:0");
        assertThat(JSON.readTree(http.get().uri("/api/knowledge/documents/{d}/versions/1/chunks", docId).retrieve()
                .body(String.class))).as("the chunk view follows the active index").hasSize(1);

        // A new version after the switch reaches the previous index too, cut the old way.
        post(docId, contract(9100));
        awaitIndexed(next, docId, 2);
        awaitIndexed(1, docId, 2);
        assertThat(statusIn(1, docId, 1)).isEqualTo("SUPERSEDED");

        // Roll back: old chunk size, new price.
        activate(1);
        assertThat(hitIds()).hasSameSizeAs(oldChunks).allMatch(id -> id.startsWith(docId + ":v2:"));
        assertThat(search("单价").path("hits").get(0).path("text").asString()).contains("9100");
    }

    @Test
    void doesNotSwitchWhileTheNewIndexLacksADocument() {
        post(docId, contract(8600));
        awaitIndexed(1, docId, 1);
        model.fail(ModelClientException.Kind.UNAVAILABLE);

        int next = startRebuild();
        await().atMost(WAIT).until(() -> "MODEL_UNAVAILABLE".equals(index.find(next, docId, 1).orElseThrow().error()));
        var refused = call(HttpMethod.POST, "/generations/" + next + "/activate");

        assertThat(refused.getStatusCode().value()).isEqualTo(409);
        assertThat(JSON.readTree(refused.getBody()).path("code").asString())
                .isEqualTo("KNOWLEDGE.INDEX_GENERATION_BEHIND");
        assertThat(generations.active().id()).isEqualTo(1);
        // Asking again resumes the same rebuild instead of starting another.
        JsonNode again = JSON.readTree(call(HttpMethod.POST, "/rebuild").getBody());
        assertThat(again.path("outcome").asString()).isEqualTo("RESUMED");
        assertThat(again.path("index").path("generation").asInt()).isEqualTo(next);

        model.fail(null);
        await().atMost(WAIT).until(() -> behind(next) == 0);
        activate(next);
    }

    @Test
    void anOlderVersionNeverStandsInForOneThatCannotBeRebuilt() {
        post(docId, contract(8600));
        awaitIndexed(1, docId, 1);
        post(docId, contract(9100));
        awaitIndexed(1, docId, 2);
        String key = jdbc.sql("SELECT object_key FROM kn_document_version WHERE doc_id = :d AND version = 2")
                .param("d", docId).query(String.class).single();
        s3.putObject(b -> b.bucket("trustscf-knowledge").key(key), RequestBody.fromString("改过的原文"));

        int next = startRebuild();
        await().atMost(WAIT).until(() -> statusIn(next, docId, 2).equals("FAILED"));
        awaitIndexed(next, docId, 1);
        assertThat(generation(next).path("behind").toString()).contains(docId);
        assertThat(call(HttpMethod.POST, "/generations/" + next + "/activate").getStatusCode().value()).isEqualTo(409);

        // The original is restored and the rebuild asked for again.
        s3.putObject(b -> b.bucket("trustscf-knowledge").key(key),
                RequestBody.fromString(contract(9100), StandardCharsets.UTF_8));
        call(HttpMethod.POST, "/rebuild");
        awaitIndexed(next, docId, 2);
        assertThat(statusIn(next, docId, 1)).isEqualTo("SUPERSEDED");
        await().atMost(WAIT).until(() -> behind(next) == 0);
        activate(next);
    }

    @Test
    void onlyTheLatestVersionIsEmbeddedAgain() {
        post(docId, contract(8600));
        awaitIndexed(1, docId, 1);
        post(docId, contract(9100));
        awaitIndexed(1, docId, 2);

        int next = startRebuild();
        await().atMost(WAIT).until(() -> statusIn(next, docId, 1).equals("SUPERSEDED"));

        // Never INDEXED in between: no chunks were ever counted for it.
        assertThat(index.find(next, docId, 1).orElseThrow().chunks()).isNull();
        assertThat(statusIn(next, docId, 2)).isEqualTo("INDEXED");
    }

    @Test
    void droppingDeletesBothStoresAndKeepsTheRecord() {
        post(docId, contract(8600));
        awaitIndexed(1, docId, 1);
        int next = startRebuild();
        await().atMost(WAIT).until(() -> behind(next) == 0);
        JsonNode built = generation(next).path("index");
        String collection = built.path("vectorCollection").asString();
        String keywordIndex = built.path("keywordIndex").asString();
        assertThat(collectionExists(collection)).isTrue();
        assertThat(indexExists(keywordIndex)).isTrue();

        assertThat(call(HttpMethod.DELETE, "/generations/1").getStatusCode().value()).as("active").isEqualTo(409);
        dropAndAwait(next);

        assertThat(collectionExists(collection)).isFalse();
        assertThat(indexExists(keywordIndex)).isFalse();
        assertThat(generation(next).path("index").path("droppedBy").asString()).isEqualTo("ops-1");
        assertThat(call(HttpMethod.POST, "/generations/" + next + "/activate").getStatusCode().value()).isEqualTo(409);
        assertThat(hitIds()).isNotEmpty();
    }

    @Test
    void aGenerationBeingDroppedHandsOutNoNewLeases() {
        post(docId, contract(8600));
        awaitIndexed(1, docId, 1);
        model.fail(ModelClientException.Kind.UNAVAILABLE);
        int next = startRebuild();
        await().atMost(WAIT).until(() -> index.find(next, docId, 1).orElseThrow().attempts() > 0);
        long versionId = index.find(next, docId, 1).orElseThrow().versionId();

        jdbc.sql("UPDATE kn_index_generation SET status = 'DROPPING', drop_requested_at = :now WHERE id = :id")
                .param("id", next).param("now", Timestamp.from(Instant.now())).update();

        Instant later = Instant.now().plusSeconds(60);
        assertThat(index.claim(next, versionId, later, later.plusSeconds(60), "token")).isFalse();
    }

    @Test
    void aSearchThatStartedBeforeTheSwitchFinishesOnTheIndexBeingDropped() throws Exception {
        post(docId, contract(8600));
        awaitIndexed(1, docId, 1);
        int next = startRebuild();
        await().atMost(WAIT).until(() -> behind(next) == 0);
        activate(next);
        String collection = generation(next).path("index").path("vectorCollection").asString();
        String keywordIndex = generation(next).path("index").path("keywordIndex").asString();

        // The search has read "next is active" and waits for its query vector while next is switched off and dropped.
        var gate = new CountDownLatch(1);
        int calls = model.embedCalls();
        model.holdEmbeddings(gate);
        var search = CompletableFuture.supplyAsync(this::hitIds);
        await().atMost(WAIT).until(() -> model.embedCalls() > calls);
        activate(1);
        assertThat(call(HttpMethod.DELETE, "/generations/" + next).getStatusCode().value()).isEqualTo(200);
        gate.countDown();

        assertThat(search.get(30, TimeUnit.SECONDS)).containsExactly(docId + ":v1:0");
        await().atMost(WAIT).until(() -> generation(next).path("index").path("status").asString().equals("DROPPED"));
        assertThat(collectionExists(collection)).isFalse();
        assertThat(indexExists(keywordIndex)).isFalse();
    }

    /** Starts a rebuild as a service configured with a backup embedding model would. */
    private IndexGeneration startRebuildWithBackupModel() {
        var e = properties.embedding();
        var withBackup = new IndexProperties(properties.env(), properties.chunking(),
                new IndexProperties.Embedding(e.dimensions(), e.sliceSize(), e.model(), "openai/text-embedding-3-large",
                        e.pauseAfterFailure()),
                properties.milvus(), properties.elasticsearch(), properties.dispatch(), properties.dropGrace());
        return new IndexGenerations(generationRows, index, stores, withBackup, Clock.systemUTC(), transactions)
                .rebuild("ops-1").generation();
    }

    private VectorSide missingVectors(int generation, String doc, int version) {
        return index.find(generation, doc, version).orElseThrow().missingVectors();
    }

    /** Every hit of the test's document as {@code chunkId/found by vectors}, and the degradations. */
    private List<String> hitsAndDegradations() {
        JsonNode result = JSON.readTree(http.post().uri("/api/knowledge/search")
                .header("Content-Type", "application/json")
                .body(Map.of("query", "运输途中温度", "topK", 20, "docIds", List.of(docId))).retrieve()
                .body(String.class));
        List<String> seen = new ArrayList<>();
        result.path("hits").forEach(h -> seen.add(h.path("chunkId").asString() + "/"
                + (h.path("vectorRank").isNumber() ? "vector" : "keyword")));
        result.path("degraded").forEach(d -> seen.add(d.path("stage").asString()));
        return seen;
    }

    @Test
    void theBackupModelKeepsIndexingAndVectorSearchGoingWhileThePrimaryIsDown() {
        post(docId, contract(8600));
        awaitIndexed(1, docId, 1);

        // Built while the backup vendor is down: searchable, but not complete, so no switch yet.
        model.failEmbeddings(ModelProvider.OPENAI, ModelClientException.Kind.UNAVAILABLE);
        IndexGeneration rebuild = startRebuildWithBackupModel();
        int next = rebuild.id();
        awaitIndexed(next, docId, 1);
        assertThat(missingVectors(next, docId, 1)).isEqualTo(VectorSide.BACKUP);
        assertThat(generation(next).path("missingVectors").path("BACKUP").asInt()).isEqualTo(1);
        assertThat(call(HttpMethod.POST, "/generations/" + next + "/activate").getStatusCode().value()).isEqualTo(409);
        model.failEmbeddings(ModelProvider.OPENAI, null);
        await().atMost(WAIT).until(() -> behind(next) == 0);
        assertThat(missingVectors(next, docId, 1)).isNull();
        activate(next);
        assertThat(hitsAndDegradations()).containsExactly(docId + ":v1:0/vector");

        // The primary vendor fails: a new version is indexed and found by its backup vectors at once.
        model.failEmbeddings(ModelProvider.QWEN, ModelClientException.Kind.UNAVAILABLE);
        post(docId, contract(9100));
        awaitIndexed(next, docId, 2);
        assertThat(missingVectors(next, docId, 2)).isEqualTo(VectorSide.PRIMARY);
        assertThat(statusIn(next, docId, 1)).isEqualTo("SUPERSEDED");
        assertThat(hitsAndDegradations()).containsExactly(docId + ":v2:0/vector", "VECTOR_PRIMARY");
        // The previous index has only the primary model, so it lacks v2 and cannot be switched back to.
        assertThat(statusIn(1, docId, 2)).isEqualTo("PENDING");
        assertThat(call(HttpMethod.POST, "/generations/1/activate").getStatusCode().value()).isEqualTo(409);

        // It recovers: the gap is filled without anyone asking.
        model.failEmbeddings(ModelProvider.QWEN, null);
        await().atMost(WAIT).until(() -> missingVectors(next, docId, 2) == null);
        await().atMost(WAIT).untilAsserted(() ->
                assertThat(hitsAndDegradations()).containsExactly(docId + ":v2:0/vector"));

        // Both collections belong to the generation and go with it.
        assertThat(collectionExists(rebuild.backupVectorCollection())).isTrue();
        await().atMost(WAIT).until(() -> behind(1) == 0);
        activate(1);
        dropAndAwait(next);
        assertThat(collectionExists(rebuild.vectorCollection())).isFalse();
        assertThat(collectionExists(rebuild.backupVectorCollection())).isFalse();
    }

    @Test
    void searchingAnIndexThatDoesNotExistFindsNothingAndDoesNotCreateIt() {
        var gone = new IndexGeneration(99, GenerationStatus.DROPPED, generations.configured(), "it_gone", "it-gone",
                "ops-1", Instant.now(), null, null, null, null, null);
        IndexStores.Stores pair = stores.of(gone);

        assertThat(pair.milvus().searchVectors(FakeModelClient.vector("温度", 1024), 5, SearchFilter.NONE)).isEmpty();
        assertThat(pair.elasticsearch().searchKeywords("温度", 5, SearchFilter.NONE)).isEmpty();
        assertThat(pair.elasticsearch().fetch(List.of("x:v1:0"))).isEmpty();

        assertThat(collectionExists("it_gone")).isFalse();
        assertThat(indexExists("it-gone")).isFalse();
    }

    @Test
    void anExpiredLeaseCannotBeTakenOverWhileItsHolderPublishes() {
        post(docId, contract(8600));
        awaitIndexed(1, docId, 1);
        long versionId = index.find(1, docId, 1).orElseThrow().versionId();
        // Held by "first" until in an hour, so the background indexer leaves it alone; the rival looks at it later.
        Instant expiry = Instant.now().plusSeconds(3600);
        jdbc.sql("UPDATE kn_index_state SET status = 'PENDING', lease = 'first', next_at = :at"
                        + " WHERE generation_id = 1 AND version_id = :id")
                .param("at", Timestamp.from(expiry)).param("id", versionId).update();
        Instant later = expiry.plusSeconds(60);

        CompletableFuture<Boolean> rival = transactions.execute(status -> {
            index.lockDocument(docId);
            assertThat(index.holdsLease(1, versionId, "first")).isTrue();
            var claim = CompletableFuture.supplyAsync(
                    () -> index.claim(1, versionId, later, later.plusSeconds(60), "second"));
            assertThatThrownBy(() -> claim.get(2, TimeUnit.SECONDS)).as("waits for the publication")
                    .isInstanceOf(TimeoutException.class);
            index.markIndexed(1, versionId, "first", 2, 1, Instant.now(), null, null);
            return claim;
        });

        assertThat(rival.join()).isFalse();
        assertThat(statusIn(1, docId, 1)).isEqualTo("INDEXED");
    }

    @Test
    void anIndexerStuckPastTheDropDoesNotBringTheStoresBack() throws Exception {
        post(docId, contract(8600));
        awaitIndexed(1, docId, 1);
        model.fail(ModelClientException.Kind.UNAVAILABLE);
        int next = startRebuild();
        await().atMost(WAIT).until(() -> index.find(next, docId, 1).orElseThrow().attempts() > 0);
        IndexGeneration rebuild = generationRows.findAll().getLast();
        assertThat(rebuild.id()).isEqualTo(next);
        // Due only in an hour: left alone by the background indexer, picked up by another one with a later clock.
        long versionId = index.find(next, docId, 1).orElseThrow().versionId();
        await().atMost(WAIT).until(() -> jdbc.sql("UPDATE kn_index_state SET next_at = :at WHERE generation_id = :g"
                        + " AND version_id = :id AND lease IS NULL").param("at", Timestamp.from(Instant.now()
                        .plusSeconds(3600))).param("g", next).param("id", versionId).update() == 1);
        var gate = new CountDownLatch(1);
        var stuckModel = new FakeModelClient();
        stuckModel.holdEmbeddings(gate);
        var stuck = new IndexDispatcher(index, versions, originals, stuckModel, generationRows, 3,
                Duration.ofMinutes(1), Duration.ofSeconds(1), Duration.ofSeconds(1),
                Clock.offset(Clock.systemUTC(), Duration.ofHours(2)), transactions,
                new ModelPauses(Duration.ZERO, Clock.systemUTC()));
        IndexTarget target = stores.target(rebuild);
        var work = CompletableFuture.runAsync(() -> stuck.index(target, index.find(next, docId, 1).orElseThrow()));
        await().atMost(WAIT).until(() -> stuckModel.embedCalls() > 0);
        assertThat(collectionExists(rebuild.vectorCollection())).isTrue();

        dropAndAwait(next);
        gate.countDown();
        work.get(30, TimeUnit.SECONDS);

        assertThat(collectionExists(rebuild.vectorCollection())).isFalse();
        assertThat(indexExists(rebuild.keywordIndex())).isFalse();
    }
}
