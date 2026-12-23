package io.github.yitingzhiqi.trustscf.knowledge.search;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import io.github.yitingzhiqi.trustscf.common.ai.EmbeddingModelId;
import io.github.yitingzhiqi.trustscf.common.ai.ModelClientException.Kind;
import io.github.yitingzhiqi.trustscf.common.ai.ModelProvider;
import io.github.yitingzhiqi.trustscf.knowledge.FakeModelClient;
import io.github.yitingzhiqi.trustscf.knowledge.document.DocumentType;
import io.github.yitingzhiqi.trustscf.knowledge.index.IndexUnavailableException;
import io.github.yitingzhiqi.trustscf.knowledge.index.ModelPauses;
import io.github.yitingzhiqi.trustscf.knowledge.index.VectorSide;
import io.github.yitingzhiqi.trustscf.knowledge.search.HybridSearchService.VectorRoute;
import io.github.yitingzhiqi.trustscf.knowledge.search.SearchResult.Degradation;
import io.github.yitingzhiqi.trustscf.knowledge.search.SearchResult.Stage;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class HybridSearchServiceTest {

    private static final EmbeddingModelId QWEN = EmbeddingModelId.parse("qwen/text-embedding-v4");
    private static final EmbeddingModelId OPENAI = EmbeddingModelId.parse("openai/text-embedding-3-large");

    private final FakeModelClient model = new FakeModelClient();
    private final FakeVectors vectors = new FakeVectors();
    private final FakeVectors backup = new FakeVectors();
    private final List<VectorRoute> routes = new ArrayList<>(List.of(
            new VectorRoute(VectorSide.PRIMARY, QWEN, vectors)));
    private final ModelPauses pauses = new ModelPauses(Duration.ofMinutes(5), Clock.systemUTC());
    private final FakeKeywords keywords = new FakeKeywords();
    private final Map<String, Integer> indexed = new HashMap<>();
    private final List<Set<String>> indexedQueries = new ArrayList<>();
    private HybridSearchService service;

    @BeforeEach
    void setUp() {
        service = service(true, Duration.ofSeconds(5));
    }

    @AfterEach
    void tearDown() {
        service.close();
    }

    /** From now on the index has a second collection, filled by another model. */
    private void withBackup() {
        routes.add(new VectorRoute(VectorSide.BACKUP, OPENAI, backup));
    }

    private HybridSearchService service(boolean rerank, Duration vectorTimeout) {
        return service(rerank, vectorTimeout, 0);
    }

    private HybridSearchService service(boolean rerank, Duration vectorTimeout, double documentWeight) {
        SearchProperties props = new SearchProperties(30, 60, 5, 20, 500, vectorTimeout,
                new SearchProperties.Rerank(rerank, 20, documentWeight), Duration.ofMillis(300));
        var index = new HybridSearchService.SearchIndex(1, routes, keywords, ids -> {
            indexedQueries.add(Set.copyOf(ids));
            Map<String, Integer> out = new HashMap<>(indexed);
            out.keySet().retainAll(ids);
            return out;
        }, 64);
        return new HybridSearchService(() -> index, model, props, pauses);
    }

    private static StoredChunk chunk(String docId, int version, int seq, String text) {
        return new StoredChunk(docId + ":v" + version + ":" + seq, docId, version, seq, "CONTRACT", "hash-" + version,
                "采购合同", "第" + seq + "条", text, seq * 100, seq * 100 + text.length(), "");
    }

    private static List<String> ids(SearchResult r) {
        return r.hits().stream().map(SearchHit::chunkId).toList();
    }

    // ---- fusion, fence, rerank ------------------------------------------------------------------

    @Test
    void fusesBothSidesAndReranksTheFusedList() {
        StoredChunk pay = chunk("c1", 1, 2, "付款期限：验收合格后 30 日内付款");
        StoredChunk temp = chunk("c1", 1, 3, "运输途中温度 2 至 8 摄氏度");
        StoredChunk law = chunk("c1", 1, 4, "争议由合同签订地法院管辖");
        indexed.put("c1", 1);
        vectors.hits(temp, law, pay);
        keywords.hits(pay, temp);
        keywords.store(pay, temp, law);

        SearchResult r = service.search("付款期限是多久", 3, SearchFilter.NONE);

        assertThat(r.reranked()).isTrue();
        assertThat(r.degraded()).isEmpty();
        assertThat(r.staleDropped()).isZero();
        // RRF alone would put temp first (1st + 2nd); the reranker moves the payment clause up.
        assertThat(ids(r).getFirst()).isEqualTo(pay.chunkId());
        SearchHit first = r.hits().getFirst();
        assertThat(first.rank()).isEqualTo(1);
        assertThat(first.vectorRank()).isEqualTo(3);
        assertThat(first.keywordRank()).isEqualTo(1);
        assertThat(first.rerankScore()).isPositive();
        assertThat(first.rrfScore()).isEqualTo(1.0 / 63 + 1.0 / 61);
        assertThat(first.text()).isEqualTo(pay.text());
        assertThat(first.contentHash()).isEqualTo("hash-1");
        assertThat(first.section()).isEqualTo("第2条");
        assertThat(r.hits()).extracting(SearchHit::rank).containsExactly(1, 2, 3);
        assertThat(keywords.fetched).containsExactly(law.chunkId()); // only the vector-only hit is fetched
    }

    @Test
    void withoutRerankTheRrfOrderIsKept() {
        try (HybridSearchService plain = service(false, Duration.ofSeconds(5))) {
            StoredChunk a = chunk("c1", 1, 0, "甲");
            StoredChunk b = chunk("c1", 1, 1, "乙");
            StoredChunk c = chunk("c1", 1, 2, "丙");
            indexed.put("c1", 1);
            vectors.hits(b, a);
            keywords.hits(b, c);
            keywords.store(a, b, c);

            SearchResult r = plain.search("乙", 2, SearchFilter.NONE);

            assertThat(r.reranked()).isFalse();
            assertThat(r.degraded()).isEmpty();
            assertThat(ids(r)).containsExactly(b.chunkId(), a.chunkId());
            assertThat(r.hits()).allSatisfy(h -> assertThat(h.rerankScore()).isNull());
            assertThat(model.rerankCalls()).isZero();
        }
    }

    @Test
    void chunksOfVersionsThatAreNoLongerIndexedAreDropped() {
        StoredChunk ghost = chunk("c1", 1, 0, "旧版单价 8600 元");
        StoredChunk current = chunk("c1", 2, 0, "新版单价 9100 元");
        StoredChunk unindexed = chunk("c2", 1, 0, "单价待定");
        indexed.put("c1", 2); // c2 has no INDEXED version at all
        vectors.hits(ghost, current, unindexed);
        keywords.hits(ghost, unindexed, current);
        keywords.store(ghost, current, unindexed);

        SearchResult r = service.search("单价", 5, SearchFilter.NONE);

        assertThat(ids(r)).containsExactly(current.chunkId());
        assertThat(r.staleDropped()).isEqualTo(2);
        assertThat(indexedQueries).containsExactly(Set.of("c1", "c2"));
    }

    @Test
    void rerankSeesOnlyTheConfiguredWindowAndTopKIsRespected() {
        List<StoredChunk> many = new ArrayList<>();
        for (int i = 0; i < 30; i++) {
            many.add(chunk("c1", 1, i, "条款 " + i));
        }
        indexed.put("c1", 1);
        keywords.hits(many.toArray(StoredChunk[]::new));
        keywords.store(many.toArray(StoredChunk[]::new));

        SearchResult r = service.search("条款 25", 3, SearchFilter.NONE);

        assertThat(r.hits()).hasSize(3);
        // "条款 25" is 26th in BM25 order, outside the 20-chunk rerank window, so it cannot be returned.
        assertThat(ids(r)).doesNotContain("c1:v1:25");
        assertThat(model.rerankCalls()).isEqualTo(1);
    }

    @Test
    void theFilterReachesBothSides() {
        SearchFilter filter = new SearchFilter(DocumentType.POLICY, List.of("p1"));
        service.search("审批", 5, filter);
        assertThat(vectors.lastFilter).isEqualTo(filter);
        assertThat(keywords.lastFilter).isEqualTo(filter);
        assertThat(vectors.lastLimit).isEqualTo(30);
        assertThat(keywords.lastLimit).isEqualTo(30);
        assertThat(vectors.lastVector).hasSize(64);
    }

    @Test
    void nothingFoundIsAnEmptyAnswerWithoutModelOrDatabaseCalls() {
        SearchResult r = service.search("不存在的内容", 5, SearchFilter.NONE);
        assertThat(r.hits()).isEmpty();
        assertThat(r.reranked()).isFalse();
        assertThat(indexedQueries).isEmpty();
        assertThat(model.rerankCalls()).isZero();
    }

    @Test
    void aVectorOnlyHitMissingFromElasticsearchIsLeftOut() {
        StoredChunk gone = chunk("c1", 1, 0, "刚被删除");
        StoredChunk kept = chunk("c1", 1, 1, "仍然存在");
        indexed.put("c1", 1);
        vectors.hits(gone, kept);
        keywords.hits(kept);
        keywords.store(kept);

        assertThat(ids(service.search("存在", 5, SearchFilter.NONE))).containsExactly(kept.chunkId());
    }

    // ---- degradation ----------------------------------------------------------------------------

    @Test
    void withoutAModelKeyItAnswersFromBm25Alone() {
        StoredChunk pay = chunk("c1", 1, 0, "付款期限 30 日");
        indexed.put("c1", 1);
        vectors.hits(pay);
        keywords.hits(pay);
        keywords.store(pay);
        model.fail(Kind.NOT_CONFIGURED);

        SearchResult r = service.search("付款", 5, SearchFilter.NONE);

        assertThat(ids(r)).containsExactly(pay.chunkId());
        assertThat(r.hits().getFirst().vectorRank()).isNull();
        assertThat(r.reranked()).isFalse();
        assertThat(r.degraded()).containsExactly(new Degradation(Stage.VECTOR, "MODEL_NOT_CONFIGURED"),
                new Degradation(Stage.RERANK, "MODEL_NOT_CONFIGURED"));
        assertThat(vectors.calls).isZero();
    }

    @Test
    void aMilvusOutageDegradesToBm25() {
        StoredChunk pay = chunk("c1", 1, 0, "付款期限 30 日");
        indexed.put("c1", 1);
        keywords.hits(pay);
        keywords.store(pay);
        vectors.failure = new IndexUnavailableException("MILVUS_UNAVAILABLE", "down", null);

        SearchResult r = service.search("付款", 5, SearchFilter.NONE);

        assertThat(ids(r)).containsExactly(pay.chunkId());
        assertThat(r.reranked()).isTrue();
        assertThat(r.degraded()).containsExactly(new Degradation(Stage.VECTOR, "MILVUS_UNAVAILABLE"));
    }

    @Test
    void aSlowVectorSideIsAbandonedAfterTheTimeout() {
        try (HybridSearchService impatient = service(true, Duration.ofMillis(200))) {
            StoredChunk pay = chunk("c1", 1, 0, "付款期限 30 日");
            indexed.put("c1", 1);
            keywords.hits(pay);
            keywords.store(pay);
            vectors.delay = Duration.ofSeconds(5);

            long start = System.nanoTime();
            SearchResult r = impatient.search("付款", 5, SearchFilter.NONE);

            assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(3));
            assertThat(ids(r)).containsExactly(pay.chunkId());
            assertThat(r.degraded()).containsExactly(new Degradation(Stage.VECTOR, "TIMEOUT"));
            // The abandoned task is interrupted, not left running (and calling the model) in the background.
            await().atMost(Duration.ofSeconds(2)).until(() -> vectors.interrupted);
        }
    }

    @Test
    void aKeywordFailureCancelsTheVectorTask() {
        vectors.delay = Duration.ofSeconds(5);
        // Fail BM25 only once the vector task is really running, so there is a running task to cancel.
        keywords.beforeSearch = () -> await().atMost(Duration.ofSeconds(2)).until(() -> vectors.sleeping);
        keywords.searchFailure = new IndexUnavailableException("ELASTICSEARCH_UNAVAILABLE", "down", null);

        assertThatThrownBy(() -> service.search("付款", 5, SearchFilter.NONE))
                .isInstanceOf(SearchUnavailableException.class);
        await().atMost(Duration.ofSeconds(2)).until(() -> vectors.interrupted);
    }

    @Test
    void aMissingVectorOnlyHitIsReplacedByTheNextFusedHit() {
        try (HybridSearchService plain = service(false, Duration.ofSeconds(5))) {
            StoredChunk gone = chunk("c1", 1, 0, "刚被删除");
            StoredChunk kept = chunk("c1", 1, 1, "仍然存在");
            indexed.put("c1", 1);
            vectors.hits(gone);
            keywords.hits(kept);
            keywords.store(kept);

            // RRF ties at rank 1; "c1:v1:0" sorts first, has no text, and must not leave the answer empty.
            SearchResult r = plain.search("存在", 1, SearchFilter.NONE);

            assertThat(ids(r)).containsExactly(kept.chunkId());
            assertThat(keywords.fetched).containsExactly(gone.chunkId());
        }
    }

    @Test
    void aRerankFailureKeepsTheRrfOrder() {
        StoredChunk a = chunk("c1", 1, 0, "甲");
        StoredChunk b = chunk("c1", 1, 1, "乙");
        indexed.put("c1", 1);
        vectors.hits(a, b);
        keywords.hits(a, b);
        keywords.store(a, b);
        model.failRerank(Kind.RATE_LIMITED);

        SearchResult r = service.search("乙", 5, SearchFilter.NONE);

        assertThat(ids(r)).containsExactly(a.chunkId(), b.chunkId());
        assertThat(r.reranked()).isFalse();
        assertThat(r.degraded()).containsExactly(new Degradation(Stage.RERANK, "MODEL_RATE_LIMITED"));
    }

    @Test
    void anElasticsearchOutageFailsTheSearch() {
        keywords.searchFailure = new IndexUnavailableException("ELASTICSEARCH_UNAVAILABLE", "down", null);
        assertThatThrownBy(() -> service.search("付款", 5, SearchFilter.NONE))
                .isInstanceOf(SearchUnavailableException.class).hasMessageContaining("ELASTICSEARCH_UNAVAILABLE");
    }

    @Test
    void aFailedChunkLookupFailsTheSearch() {
        StoredChunk a = chunk("c1", 1, 0, "甲");
        indexed.put("c1", 1);
        vectors.hits(a);
        keywords.fetchFailure = new IndexUnavailableException("ELASTICSEARCH_UNAVAILABLE", "down", null);

        assertThatThrownBy(() -> service.search("甲", 5, SearchFilter.NONE))
                .isInstanceOf(SearchUnavailableException.class);
    }

    // ---- a second embedding model, a stand-in reranker (ADR-0047) ---------------------------------

    /** One chunk only the primary vectors find, one only the backup vectors find. */
    private StoredChunk[] oneHitPerCollection() {
        withBackup();
        StoredChunk a = chunk("c1", 1, 0, "甲");
        StoredChunk b = chunk("c1", 1, 1, "乙");
        indexed.put("c1", 1);
        vectors.hits(a);
        backup.hits(b);
        keywords.store(a, b);
        return new StoredChunk[] {a, b};
    }

    @Test
    void theBackupVectorsAreNotUsedWhileThePrimaryModelWorks() {
        StoredChunk[] c = oneHitPerCollection();

        SearchResult r = service.search("付款", 5, SearchFilter.NONE);

        assertThat(ids(r)).containsExactly(c[0].chunkId());
        assertThat(r.degraded()).isEmpty();
        assertThat(model.embeddedBy()).containsExactly(ModelProvider.QWEN);
    }

    @Test
    void aFailedPrimaryModelIsReplacedByTheBackupModelAndItsOwnCollection() {
        StoredChunk[] c = oneHitPerCollection();
        model.failEmbeddings(ModelProvider.QWEN, Kind.NOT_CONFIGURED);

        SearchResult r = service.search("付款", 5, SearchFilter.NONE);

        assertThat(ids(r)).containsExactly(c[1].chunkId());
        assertThat(r.degraded()).containsExactly(new Degradation(Stage.VECTOR_PRIMARY, "MODEL_NOT_CONFIGURED"));
        assertThat(backup.lastVector).isEqualTo(FakeModelClient.vector(ModelProvider.OPENAI, "付款", 64));
        assertThat(vectors.calls).as("never searched with another model's vector").isZero();

        // The next search does not wait for the broken model again.
        SearchResult next = service.search("付款", 5, SearchFilter.NONE);
        assertThat(ids(next)).containsExactly(c[1].chunkId());
        assertThat(next.degraded()).containsExactly(new Degradation(Stage.VECTOR_PRIMARY, "MODEL_PAUSED"));
        assertThat(model.embeddedBy()).containsExactly(ModelProvider.QWEN, ModelProvider.OPENAI, ModelProvider.OPENAI);
    }

    @Test
    void aPrimaryModelThatHangsLeavesTimeForTheBackup() {
        StoredChunk[] c = oneHitPerCollection();
        model.hangEmbeddings(ModelProvider.QWEN);

        SearchResult r = service.search("付款", 5, SearchFilter.NONE);

        assertThat(ids(r)).containsExactly(c[1].chunkId());
        assertThat(r.degraded()).containsExactly(new Degradation(Stage.VECTOR_PRIMARY, "MODEL_UNAVAILABLE"));
    }

    @Test
    void aPausedPrimaryModelIsStillAskedWhenTheBackupFails() {
        StoredChunk[] c = oneHitPerCollection();
        pauses.failed(QWEN);
        model.failEmbeddings(ModelProvider.OPENAI, Kind.UNAVAILABLE);

        SearchResult r = service.search("付款", 5, SearchFilter.NONE);

        assertThat(ids(r)).containsExactly(c[0].chunkId());
        assertThat(r.degraded()).isEmpty();
        assertThat(pauses.paused(QWEN)).isFalse();
    }

    @Test
    void withBothModelsDownTheSearchDegradesToBm25() {
        StoredChunk[] c = oneHitPerCollection();
        keywords.hits(c[1]);
        model.failEmbeddings(ModelProvider.QWEN, Kind.UNAVAILABLE);
        model.failEmbeddings(ModelProvider.OPENAI, Kind.RATE_LIMITED);

        SearchResult r = service.search("乙", 5, SearchFilter.NONE);

        assertThat(ids(r)).containsExactly(c[1].chunkId());
        assertThat(r.degraded()).containsExactly(new Degradation(Stage.VECTOR, "MODEL_RATE_LIMITED"));
    }

    @Test
    void scoresFromAStandInRerankerAreReportedOnce() {
        StoredChunk first = clause("f1", "保理商：甲方保理公司");
        StoredChunk second = clause("f2", "保理商：乙方保理公司");
        indexed.put("f1", 1);
        indexed.put("f2", 1);
        vectors.hits(first, second);
        keywords.store(first, second);
        try (HybridSearchService twoLevel = service(true, Duration.ofSeconds(5), 0.5)) {
            assertThat(twoLevel.search("融资利率", 2, SearchFilter.NONE).calibratedScores()).isTrue();
            model.rerankedBy(req -> ModelProvider.DEEPSEEK);

            SearchResult r = twoLevel.search("融资利率", 2, SearchFilter.NONE);

            assertThat(r.reranked()).isTrue();
            assertThat(r.calibratedScores()).isFalse();
            assertThat(r.degraded()).containsExactly(new Degradation(Stage.RERANK_PRIMARY, "SCORED_BY_DEEPSEEK"));

            // Only the document scores come from the stand-in: the chunk scores keep their meaning.
            model.rerankedBy(req -> req.documents().stream().anyMatch(d -> d.contains("融资利率"))
                    ? ModelProvider.QWEN : ModelProvider.DEEPSEEK);
            SearchResult mixed = twoLevel.search("融资利率", 2, SearchFilter.NONE);
            assertThat(mixed.calibratedScores()).isTrue();
            assertThat(mixed.degraded()).containsExactly(new Degradation(Stage.DOCUMENT_RERANK, "SCORED_BY_DEEPSEEK"));
        }
    }

    // ---- validation -------------------------------------------------------------------------------

    @Test
    void badQueriesAndTopKAreRejected() {
        assertThatThrownBy(() -> service.search(null, 5, SearchFilter.NONE)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.search("  ", 5, SearchFilter.NONE)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.search("长".repeat(501), 5, SearchFilter.NONE))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.search("q", 0, SearchFilter.NONE)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.search("q", 21, SearchFilter.NONE)).isInstanceOf(IllegalArgumentException.class);
        assertThat(service.search(" " + "长".repeat(500) + " ", 20, SearchFilter.NONE).hits()).isEmpty();
        assertThat(keywords.lastQuery).isEqualTo("长".repeat(500));
    }

    @Test
    void settingsAreChecked() {
        var rerank = new SearchProperties.Rerank(true, 10, 0);
        assertThatThrownBy(() -> new SearchProperties(30, 60, 5, 20, 500, Duration.ofSeconds(1), rerank,
                Duration.ofMillis(500)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new SearchProperties(30, 0, 5, 20, 500, Duration.ofSeconds(1),
                new SearchProperties.Rerank(false, 0, 0), Duration.ofMillis(500))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new SearchProperties(30, 60, 5, 20, 500, Duration.ZERO,
                new SearchProperties.Rerank(false, 0, 0), Duration.ofMillis(500))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rerankTextCarriesTitleAndSection() {
        assertThat(HybridSearchService.rerankText(chunk("c1", 1, 2, "正文"))).isEqualTo("采购合同 / 第2条\n正文");
        assertThat(HybridSearchService.rerankText(new StoredChunk("x", "x", 1, 0, "OTHER", "h", "", "", "正文", 0, 2,
                null))).isEqualTo("正文");
    }

    private static StoredChunk clause(String docId, String context) {
        return new StoredChunk(docId + ":v1:3", docId, 1, 3, "CONTRACT", "h", "保理合同", "第三条 融资与费用",
                "年化融资利率：8%", 300, 310, context);
    }

    @Test
    void theDocumentScorePicksTheRightOneOfTwoLookAlikeClauses() {
        StoredChunk first = clause("f1", "保理商：甲方保理公司");
        StoredChunk second = clause("f2", "保理商：乙方保理公司");
        indexed.put("f1", 1);
        indexed.put("f2", 1);
        vectors.hits(first, second);
        keywords.hits(first, second);
        keywords.store(first, second);

        // Same clause text: on its own the reranker cannot tell them apart and keeps the fused order.
        SearchResult chunkOnly = service.search("乙方保理公司的融资利率", 2, SearchFilter.NONE);
        assertThat(ids(chunkOnly)).containsExactly(first.chunkId(), second.chunkId());
        assertThat(chunkOnly.hits().getFirst().documentScore()).isNull();

        try (HybridSearchService twoLevel = service(true, Duration.ofSeconds(5), 0.5)) {
            int before = model.rerankCalls();
            SearchResult r = twoLevel.search("乙方保理公司的融资利率", 2, SearchFilter.NONE);

            assertThat(ids(r)).containsExactly(second.chunkId(), first.chunkId());
            SearchHit top = r.hits().getFirst();
            assertThat(top.documentScore()).isGreaterThan(r.hits().get(1).documentScore());
            // rerankScore stays the chunk's own score, so the answer threshold keeps its meaning.
            assertThat(top.rerankScore()).isEqualTo(r.hits().get(1).rerankScore());
            assertThat(model.rerankCalls() - before).isEqualTo(2);
            assertThat(r.degraded()).isEmpty();
        }
    }

    @Test
    void oneDocumentNeedsNoDocumentRerank() {
        StoredChunk a = chunk("c1", 1, 0, "甲方条款");
        StoredChunk b = chunk("c1", 1, 1, "乙方条款");
        indexed.put("c1", 1);
        vectors.hits(a, b);
        keywords.hits(a, b);
        keywords.store(a, b);
        try (HybridSearchService twoLevel = service(true, Duration.ofSeconds(5), 0.5)) {
            int before = model.rerankCalls();
            SearchResult r = twoLevel.search("乙方", 2, SearchFilter.NONE);
            assertThat(ids(r)).containsExactly(b.chunkId(), a.chunkId());
            assertThat(model.rerankCalls() - before).isEqualTo(1);
        }
    }

    @Test
    void aDocumentRerankFailureKeepsTheChunkOrderAndSaysSo() {
        StoredChunk first = clause("f1", "保理商：甲方保理公司");
        StoredChunk second = clause("f2", "保理商：乙方保理公司");
        indexed.put("f1", 1);
        indexed.put("f2", 1);
        vectors.hits(first, second);
        keywords.hits(first, second);
        keywords.store(first, second);
        model.failRerankWhen(req -> req.documents().stream().noneMatch(d -> d.contains("融资利率")));
        try (HybridSearchService twoLevel = service(true, Duration.ofSeconds(5), 0.5)) {
            SearchResult r = twoLevel.search("乙方保理公司的融资利率", 2, SearchFilter.NONE);

            assertThat(r.reranked()).isTrue();
            assertThat(ids(r)).containsExactly(first.chunkId(), second.chunkId());
            assertThat(r.hits()).allSatisfy(h -> assertThat(h.documentScore()).isNull());
            assertThat(r.degraded()).containsExactly(new Degradation(Stage.DOCUMENT_RERANK, "MODEL_UNAVAILABLE"));
        }
    }

    @Test
    void documentTextIsTheTitleAndTheOpening() {
        assertThat(HybridSearchService.documentText(clause("f1", "保理商：甲"))).isEqualTo("保理合同\n保理商：甲");
        assertThat(HybridSearchService.documentText(clause("f1", ""))).isEqualTo("保理合同");
    }

    @Test
    void debugShowsEveryRouteWithRanksAndScores() {
        StoredChunk a = chunk("c1", 1, 0, "甲");
        StoredChunk b = chunk("c1", 1, 1, "乙");
        StoredChunk old = chunk("c2", 1, 0, "乙旧");
        indexed.put("c1", 1);
        indexed.put("c2", 2);
        vectors.hits(a, old);
        keywords.hits(b, a);
        keywords.store(a, b, old);

        SearchResult r = service.search("乙", 1, SearchFilter.NONE, true);

        var d = r.debug();
        assertThat(d.vector()).extracting(SearchResult.RouteHit::chunkId).containsExactly(a.chunkId(), old.chunkId());
        assertThat(d.vector()).extracting(SearchResult.RouteHit::rank).containsExactly(1, 2);
        assertThat(d.keyword()).extracting(SearchResult.RouteHit::chunkId).containsExactly(b.chunkId(), a.chunkId());
        assertThat(d.fused()).extracting(SearchResult.FusedHit::chunkId).contains(old.chunkId());
        assertThat(d.fused()).filteredOn(SearchResult.FusedHit::stale).extracting(SearchResult.FusedHit::chunkId)
                .containsExactly(old.chunkId());
        // The whole rerank window, though only one hit is returned.
        assertThat(d.reranked()).hasSize(2);
        assertThat(d.reranked().getFirst().chunkId()).isEqualTo(r.hits().getFirst().chunkId());
        assertThat(service.search("乙", 1, SearchFilter.NONE).debug()).isNull();
    }

    // ---- fakes ------------------------------------------------------------------------------------

    private static final class FakeVectors implements VectorSearch {
        private List<VectorHit> hits = List.of();
        volatile RuntimeException failure;
        volatile Duration delay;
        volatile boolean interrupted;
        volatile boolean sleeping;
        int calls;
        SearchFilter lastFilter;
        int lastLimit;
        float[] lastVector;

        void hits(StoredChunk... chunks) {
            List<VectorHit> list = new ArrayList<>();
            for (int i = 0; i < chunks.length; i++) {
                list.add(new VectorHit(chunks[i].chunkId(), chunks[i].docId(), chunks[i].version(), 0.9 - i * 0.01));
            }
            hits = list;
        }

        @Override
        public List<VectorHit> searchVectors(float[] vector, int limit, SearchFilter filter) {
            calls++;
            lastVector = vector;
            lastLimit = limit;
            lastFilter = filter;
            if (delay != null) {
                try {
                    sleeping = true;
                    Thread.sleep(delay);
                } catch (InterruptedException e) {
                    interrupted = true;
                    Thread.currentThread().interrupt();
                    throw new IndexUnavailableException("MILVUS_UNAVAILABLE", "interrupted", e);
                }
            }
            if (failure != null) {
                throw failure;
            }
            return hits;
        }
    }

    private static final class FakeKeywords implements KeywordSearch {
        private List<KeywordHit> hits = List.of();
        private final Map<String, StoredChunk> store = new LinkedHashMap<>();
        final List<String> fetched = new ArrayList<>();
        RuntimeException searchFailure;
        Runnable beforeSearch;
        RuntimeException fetchFailure;
        SearchFilter lastFilter;
        int lastLimit;
        String lastQuery;

        void hits(StoredChunk... chunks) {
            List<KeywordHit> list = new ArrayList<>();
            for (int i = 0; i < chunks.length; i++) {
                list.add(new KeywordHit(chunks[i], 10.0 - i));
            }
            hits = list;
        }

        void store(StoredChunk... chunks) {
            for (StoredChunk c : chunks) {
                store.put(c.chunkId(), c);
            }
        }

        @Override
        public List<KeywordHit> searchKeywords(String query, int limit, SearchFilter filter) {
            lastQuery = query;
            lastLimit = limit;
            lastFilter = filter;
            if (beforeSearch != null) {
                beforeSearch.run();
            }
            if (searchFailure != null) {
                throw searchFailure;
            }
            return hits;
        }

        @Override
        public Map<String, StoredChunk> fetch(Collection<String> chunkIds) {
            if (fetchFailure != null) {
                throw fetchFailure;
            }
            fetched.addAll(chunkIds);
            Map<String, StoredChunk> out = new LinkedHashMap<>();
            chunkIds.forEach(id -> {
                if (store.containsKey(id)) {
                    out.put(id, store.get(id));
                }
            });
            return out;
        }
    }
}
