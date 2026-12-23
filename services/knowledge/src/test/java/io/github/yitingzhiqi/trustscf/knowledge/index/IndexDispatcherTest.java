package io.github.yitingzhiqi.trustscf.knowledge.index;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.github.yitingzhiqi.trustscf.common.ai.EmbeddingModelId;
import io.github.yitingzhiqi.trustscf.common.ai.ModelClientException;
import io.github.yitingzhiqi.trustscf.common.ai.ModelProvider;
import io.github.yitingzhiqi.trustscf.knowledge.FakeModelClient;
import io.github.yitingzhiqi.trustscf.knowledge.document.AnchorStatus;
import io.github.yitingzhiqi.trustscf.knowledge.document.DocumentIds;
import io.github.yitingzhiqi.trustscf.knowledge.document.DocumentRepository;
import io.github.yitingzhiqi.trustscf.knowledge.document.DocumentType;
import io.github.yitingzhiqi.trustscf.knowledge.document.DocumentVersion;
import io.github.yitingzhiqi.trustscf.knowledge.document.InMemoryObjectStore;
import io.github.yitingzhiqi.trustscf.knowledge.index.IndexTarget.Vectors;
import io.github.yitingzhiqi.trustscf.ledger.api.Digest;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionOperations;

class IndexDispatcherTest {

    private static final DocumentLead NO_LEAD = DocumentLead.of("", null, 0);

    private static final Instant NOW = Instant.parse("2026-12-10T08:00:00Z");
    private static final long ID = 7;
    private static final EmbeddingModelId QWEN = EmbeddingModelId.parse("qwen/text-embedding-v4");
    private static final EmbeddingModelId OPENAI = EmbeddingModelId.parse("openai/text-embedding-3-large");
    private static final String DOC = "contract-1";
    private static final String TEXT = """
            # 采购合同

            ## 第一条 标的

            - 货物：海南金煌芒

            ## 第二条 付款

            - 单价：8600 元/吨

            ## 第三条 交付

            - 交付地点：广州冷库
            """;
    private static final DocumentLead LEAD = DocumentLead.of(TEXT, "采购合同", DocumentLead.DEFAULT_MAX_CHARS);
    private static final String HASH = Digest.sha256(TEXT.getBytes(StandardCharsets.UTF_8)).toHex();

    /** Not 1, so a call that ignores the generation shows up. */
    private static final int GEN = 3;

    private final IndexGenerationRepository generations = mock(IndexGenerationRepository.class);
    private final IndexRepository index = mock(IndexRepository.class);
    private final DocumentRepository versions = mock(DocumentRepository.class);
    private final InMemoryObjectStore originals = new InMemoryObjectStore();
    private final FakeModelClient model = new FakeModelClient();
    private final InMemoryChunkStore milvus = new InMemoryChunkStore("milvus");
    private final InMemoryChunkStore elasticsearch = new InMemoryChunkStore("elasticsearch");
    private final InMemoryChunkStore backup = new InMemoryChunkStore("milvus-backup");
    private final ModelPauses pauses = new ModelPauses(Duration.ofSeconds(30), Clock.fixed(NOW, ZoneOffset.UTC));
    private final IndexDispatcher dispatcher = new IndexDispatcher(index, versions, originals, model,
            generations, 2, Duration.ofMinutes(2), Duration.ofSeconds(2), Duration.ofSeconds(10), Clock.fixed(NOW, ZoneOffset.UTC),
            TransactionOperations.withoutTransaction(), pauses);

    private final IndexTarget target = new IndexTarget(GEN, 64, new MarkdownChunker(100, 20),
            elasticsearch, List.of(new Vectors(VectorSide.PRIMARY, QWEN, milvus)));
    private final IndexTarget twoModels = new IndexTarget(GEN, 64, new MarkdownChunker(100, 20), elasticsearch,
            List.of(new Vectors(VectorSide.PRIMARY, QWEN, milvus), new Vectors(VectorSide.BACKUP, OPENAI, backup)));

    private static DocumentVersion version() {
        return new DocumentVersion(ID, DOC, 2, DocumentType.CONTRACT, "采购合同", "text/markdown", TEXT.length(), HASH,
                DocumentIds.objectKey(DOC, HASH), DocumentIds.anchorKey(DOC, 2), AnchorStatus.SUBMITTED, 1, NOW, null,
                5L, NOW, NOW);
    }

    private static IndexState pending(int attempts) {
        return new IndexState(ID, DOC, 2, IndexStatus.PENDING, attempts, NOW, null, null, null, null);
    }

    @BeforeEach
    void setUp() {
        originals.put(DocumentIds.objectKey(DOC, HASH), TEXT.getBytes(StandardCharsets.UTF_8), "text/markdown");
        when(versions.findById(ID)).thenReturn(Optional.of(version()));
        when(index.claim(eq(GEN), eq(ID), eq(NOW), eq(NOW.plus(Duration.ofMinutes(2))), anyString())).thenReturn(true);
        when(index.renewLease(eq(GEN), eq(ID), anyString(), any())).thenReturn(true);
        when(index.holdsLease(eq(GEN), eq(ID), anyString())).thenReturn(true);
        when(generations.lockWritable(GEN)).thenReturn(true);
        when(index.findById(GEN, ID)).thenReturn(Optional.of(pending(1)));
    }

    @Test
    void chunksEmbedsAndWritesEveryChunkToBothStoresUnderStableIds() {
        dispatcher.index(target, pending(0));

        List<String> ids = List.of("contract-1:v2:0", "contract-1:v2:1", "contract-1:v2:2");
        assertThat(milvus.ids()).isEqualTo(ids);
        assertThat(elasticsearch.ids()).isEqualTo(ids);
        var first = milvus.entries().get("contract-1:v2:0");
        assertThat(first.chunk().text()).isEqualTo("- 货物：海南金煌芒");
        assertThat(first.vector()).hasSize(64);
        assertThat(Arrays.equals(first.vector(), FakeModelClient.vector(
                IndexDispatcher.embeddingInput(version(), first.chunk(), LEAD), 64))).isTrue();
        assertThat(LEAD.text()).isEqualTo("第一条 标的 货物：海南金煌芒 第二条 付款 单价：8600 元/吨 第三条 交付 交付地点：广州冷库");
        verify(index).lockDocument(DOC);
        verify(index).markIndexed(eq(GEN), eq(ID), anyString(), eq(1), eq(3), eq(NOW), isNull(), any());
        verify(index).supersedeOlderIndexed(GEN, DOC, 2);
    }

    @Test
    void embedsInSlicesAndRenewsTheLeaseAfterEach() {
        dispatcher.index(target, pending(0));

        // 3 chunks, slices of 2: two model calls, two writes per store, two lease renewals.
        assertThat(model.embedCalls()).isEqualTo(2);
        assertThat(model.embeddedTexts()).isEqualTo(3);
        assertThat(milvus.upserts).isEqualTo(2);
        verify(index, times(2)).renewLease(eq(GEN), eq(ID), anyString(), eq(NOW.plus(Duration.ofMinutes(2))));
    }

    @Test
    void theEmbeddedTextCarriesTitleAndHeadingsButTheChunkKeepsTheOriginalCharacters() {
        Chunk c = new Chunk(DOC, 2, 0, List.of("采购合同", "第二条 付款"), "- 单价：8600 元/吨", 0, 13);
        assertThat(IndexDispatcher.embeddingInput(version(), c, NO_LEAD)).isEqualTo("采购合同 / 第二条 付款\n- 单价：8600 元/吨");
        Chunk preface = new Chunk(DOC, 2, 0, List.of(), "前言", 0, 2);
        assertThat(IndexDispatcher.embeddingInput(version(), preface, NO_LEAD)).isEqualTo("采购合同\n前言");
    }

    @Test
    void theEmbeddedTextCarriesTheDocumentOpeningUnlessTheChunkAlreadyHoldsIt() {
        var lead = new DocumentLead("买方：甲果业有限公司 卖方：乙农产品有限公司", 10, 40);
        Chunk price = new Chunk(DOC, 2, 3, List.of("采购合同", "第二条 付款"), "- 单价：8600 元/吨", 100, 113);
        assertThat(IndexDispatcher.embeddingInput(version(), price, lead))
                .isEqualTo("采购合同 / 第二条 付款\n文档开头：买方：甲果业有限公司 卖方：乙农产品有限公司\n- 单价：8600 元/吨");
        Chunk parties = new Chunk(DOC, 2, 0, List.of("采购合同"), "x".repeat(50), 0, 50);
        assertThat(IndexDispatcher.embeddingInput(version(), parties, lead)).isEqualTo("采购合同\n" + "x".repeat(50));
    }

    @Test
    void removesOlderVersionsAndLeftOversOfThisOne() {
        milvus.put(new Chunk(DOC, 1, 0, List.of(), "旧版本", 0, 3));
        milvus.put(new Chunk(DOC, 2, 9, List.of(), "上次多出的片", 0, 6));
        milvus.put(new Chunk("contract-2", 1, 0, List.of(), "别的文档", 0, 4));

        dispatcher.index(target, pending(0));

        assertThat(milvus.ids()).containsExactly("contract-1:v2:0", "contract-1:v2:1", "contract-1:v2:2",
                "contract-2:v1:0");
    }

    @Test
    void reindexingTheSameVersionWritesTheSameChunksAgain() {
        dispatcher.index(target, pending(0));
        var before = milvus.ids();
        dispatcher.index(target, pending(1));

        assertThat(milvus.ids()).isEqualTo(before);
        assertThat(elasticsearch.ids()).isEqualTo(before);
    }

    @Test
    void skipsAVersionThatANewerIndexedOneReplacesAndRemovesWhatItMayHaveWritten() {
        milvus.put(new Chunk(DOC, 2, 0, List.of(), "崩溃前写下的片", 0, 7));
        when(index.hasNewerIndexed(GEN, DOC, 2)).thenReturn(true);

        dispatcher.index(target, pending(0));

        verify(index).markSuperseded(eq(GEN), eq(ID), anyString(), eq(1));
        assertThat(model.embedCalls()).isZero();
        assertThat(milvus.ids()).isEmpty();
    }

    @Test
    void aNewerVersionThatIsOnlyPendingDoesNotStopThisOne() {
        // v3 imported but not indexed yet: v2 must still be published, or the document would have nothing searchable.
        milvus.put(new Chunk(DOC, 1, 0, List.of(), "上一个已建索引的版本", 0, 10));

        dispatcher.index(target, pending(0));

        verify(index).markIndexed(eq(GEN), eq(ID), anyString(), eq(1), eq(3), eq(NOW), isNull(), any());
        assertThat(milvus.ids()).allMatch(id -> id.startsWith("contract-1:v2:"));
    }

    @Test
    void takesItsChunksBackWhenANewerVersionGetsIndexedWhileIndexing() {
        milvus.put(new Chunk(DOC, 3, 0, List.of(), "新版本", 0, 3));
        when(index.hasNewerIndexed(GEN, DOC, 2)).thenReturn(false, true);

        dispatcher.index(target, pending(0));

        assertThat(milvus.ids()).as("only v3 stays").containsExactly("contract-1:v3:0");
        assertThat(elasticsearch.ids()).isEmpty();
        verify(index).markSuperseded(eq(GEN), eq(ID), anyString(), eq(1));
        verify(index, never()).markIndexed(eq(GEN), anyLong(), anyString(), anyInt(), anyInt(), any(), any(), any());
    }

    @Test
    void anIndexerThatLostItsLeaseTouchesNothingTheNewOwnerPublished() {
        // Another indexer took over after our lease expired and already published v2, removing v1.
        milvus.put(new Chunk(DOC, 1, 0, List.of(), "旧版本", 0, 3));
        when(index.renewLease(eq(GEN), eq(ID), anyString(), any())).thenReturn(false);

        dispatcher.index(target, pending(0));

        assertThat(milvus.ids()).as("no delete at all").contains("contract-1:v1:0", "contract-1:v2:0");
        verify(index, never()).markIndexed(eq(GEN), anyLong(), anyString(), anyInt(), anyInt(), any(), any(), any());
        verify(index, never()).markSuperseded(eq(GEN), anyLong(), anyString(), anyInt());
    }

    @Test
    void anIndexerThatLostItsLeaseJustBeforePublishingDoesNotPublish() {
        milvus.put(new Chunk(DOC, 1, 0, List.of(), "旧版本", 0, 3));
        when(index.holdsLease(eq(GEN), eq(ID), anyString())).thenReturn(false);

        dispatcher.index(target, pending(0));

        assertThat(milvus.ids()).contains("contract-1:v1:0");
        verify(index, never()).markIndexed(eq(GEN), anyLong(), anyString(), anyInt(), anyInt(), any(), any(), any());
    }

    @Test
    void everyStateChangeCarriesTheTokenTheLeaseWasClaimedWith() {
        var token = org.mockito.ArgumentCaptor.forClass(String.class);
        dispatcher.index(target, pending(0));

        verify(index).claim(eq(GEN), eq(ID), eq(NOW), any(), token.capture());
        verify(index).markIndexed(eq(GEN), eq(ID), eq(token.getValue()), eq(1), eq(3), eq(NOW), isNull(), any());
        verify(index, times(2)).renewLease(eq(GEN), eq(ID), eq(token.getValue()), any());
    }

    @Test
    void doesNothingWithoutTheLease() {
        when(index.claim(eq(GEN), anyLong(), any(), any(), anyString())).thenReturn(false);

        dispatcher.index(target, pending(0));

        assertThat(model.embedCalls()).isZero();
        verify(index, never()).markRetry(eq(GEN), anyLong(), anyString(), anyInt(), any(), anyString());
    }

    @Test
    void aMissingOriginalFailsForGood() {
        originals.delete(DocumentIds.objectKey(DOC, HASH));

        dispatcher.index(target, pending(0));

        verify(index).markFailed(eq(GEN), eq(ID), anyString(), eq(1), eq("ORIGINAL_MISSING"));
        assertThat(model.embedCalls()).isZero();
    }

    @Test
    void anAlteredOriginalIsNeverIndexed() {
        originals.replace(DocumentIds.objectKey(DOC, HASH), "# 采购合同\n\n- 单价：1 元/吨\n".getBytes(StandardCharsets.UTF_8));

        dispatcher.index(target, pending(0));

        verify(index).markFailed(eq(GEN), eq(ID), anyString(), eq(1), eq("CONTENT_MISMATCH"));
        assertThat(milvus.ids()).isEmpty();
    }

    @Test
    void aModelOutageRetriesWithGrowingBackoff() {
        model.fail(ModelClientException.Kind.UNAVAILABLE);

        dispatcher.index(target, pending(2));

        // Third attempt: 2s * 2^2 = 8s.
        verify(index).markRetry(eq(GEN), eq(ID), anyString(), eq(3), eq(NOW.plusSeconds(8)), eq("MODEL_UNAVAILABLE"));
        verify(index, never()).markFailed(eq(GEN), anyLong(), anyString(), anyInt(), anyString());
    }

    @Test
    void aMissingModelKeyWaitsForTheKeyInsteadOfFailing() {
        model.fail(ModelClientException.Kind.NOT_CONFIGURED);

        dispatcher.index(target, pending(9));

        verify(index).markRetry(eq(GEN), eq(ID), anyString(), eq(10), eq(NOW.plusSeconds(10)), eq("MODEL_NOT_CONFIGURED"));
    }

    @Test
    void aStoreOutageRetries() {
        elasticsearch.setDown(true);

        dispatcher.index(target, pending(0));

        verify(index).markRetry(eq(GEN), eq(ID), anyString(), eq(1), eq(NOW.plusSeconds(2)), eq("ELASTICSEARCH_UNAVAILABLE"));
        verify(index, never()).markIndexed(eq(GEN), anyLong(), anyString(), anyInt(), anyInt(), any(), any(), any());
    }

    @Test
    void anObjectStoreOutageRetries() {
        originals.setDown(true);

        dispatcher.index(target, pending(0));

        verify(index).markRetry(eq(GEN), eq(ID), anyString(), eq(1), eq(NOW.plusSeconds(2)), eq("STORAGE_UNAVAILABLE"));
    }

    @Test
    void indexDueWorksThroughTheDueVersions() {
        when(index.findDue(GEN, NOW, 5)).thenReturn(List.of(pending(0)));

        assertThat(dispatcher.indexDue(target, 5)).isEqualTo(1);
        var order = inOrder(index);
        order.verify(index).enqueueMissing(GEN, NOW);
        order.verify(index).findDue(GEN, NOW, 5);
        verify(index).markIndexed(eq(GEN), eq(ID), anyString(), eq(1), eq(3), eq(NOW), isNull(), any());
    }

    @Test
    void aGenerationAlreadyBeingDroppedIsNotTouched() {
        when(generations.lockWritable(GEN)).thenReturn(false);

        dispatcher.index(target, pending(0));

        assertThat(milvus.readied).as("ensureReady would create the collection again").isZero();
        assertThat(model.embedCalls()).isZero();
        verify(index, never()).markIndexed(anyInt(), anyLong(), anyString(), anyInt(), anyInt(), any(), any(), any());
    }

    @Test
    void aGenerationDroppedWhileEmbeddingIsNotWritten() {
        when(generations.lockWritable(GEN)).thenReturn(true).thenReturn(false);

        dispatcher.index(target, pending(0));

        assertThat(model.embedCalls()).isEqualTo(1);
        assertThat(milvus.upserts).isZero();
        assertThat(elasticsearch.upserts).isZero();
        verify(index, never()).markIndexed(anyInt(), anyLong(), anyString(), anyInt(), anyInt(), any(), any(), any());
    }

    @Test
    void aGenerationDroppedJustBeforePublishingIsNotPublished() {
        // ensureReady, two slices, then the publication.
        when(generations.lockWritable(GEN)).thenReturn(true).thenReturn(true).thenReturn(true).thenReturn(false);

        dispatcher.index(target, pending(0));

        assertThat(milvus.upserts).isEqualTo(2);
        verify(index, never()).lockDocument(anyString());
        verify(index, never()).markIndexed(anyInt(), anyLong(), anyString(), anyInt(), anyInt(), any(), any(), any());
    }

    @Test
    void publishingLocksTheGenerationBeforeTheDocument() {
        dispatcher.index(target, pending(0));

        var order = inOrder(generations, index);
        order.verify(generations, times(4)).lockWritable(GEN);
        order.verify(index).lockDocument(DOC);
        order.verify(index).markIndexed(eq(GEN), eq(ID), anyString(), eq(1), eq(3), eq(NOW), isNull(), any());
    }

    @Test
    void eachGenerationIsWrittenWithItsOwnChunkerAndVectorSize() {
        var other = new InMemoryChunkStore("other");
        when(index.claim(eq(4), eq(ID), any(), any(), anyString())).thenReturn(true);
        when(index.renewLease(eq(4), eq(ID), anyString(), any())).thenReturn(true);
        when(index.holdsLease(eq(4), eq(ID), anyString())).thenReturn(true);
        when(generations.lockWritable(4)).thenReturn(true);

        dispatcher.index(target, pending(0));
        dispatcher.index(new IndexTarget(4, 128, new MarkdownChunker(100, 20, 0), new InMemoryChunkStore("es"),
                List.of(new Vectors(VectorSide.PRIMARY, QWEN, other))), pending(0));

        Chunk chunk = other.entries().get("contract-1:v2:0").chunk();
        assertThat(other.entries().get("contract-1:v2:0").vector())
                .isEqualTo(FakeModelClient.vector(IndexDispatcher.embeddingInput(version(), chunk, NO_LEAD), 128));
        assertThat(milvus.entries().get("contract-1:v2:0").vector()).hasSize(64);
    }

    // ---- a second embedding model (ADR-0047) --------------------------------------------------------

    private static final List<String> IDS = List.of("contract-1:v2:0", "contract-1:v2:1", "contract-1:v2:2");

    private static IndexState lacking(VectorSide side, int attempts) {
        return new IndexState(ID, DOC, 2, IndexStatus.INDEXED, attempts, NOW, null, 3, NOW, side);
    }

    private void assertVectorsOf(ModelProvider provider, InMemoryChunkStore store) {
        assertThat(store.ids()).isEqualTo(IDS);
        assertThat(store.entries().values()).allSatisfy(e -> assertThat(e.vector()).isEqualTo(FakeModelClient.vector(
                provider, IndexDispatcher.embeddingInput(version(), e.chunk(), LEAD), 64)));
    }

    @Test
    void everyCollectionHoldsOnlyVectorsOfItsOwnModel() {
        dispatcher.index(twoModels, pending(0));

        assertVectorsOf(ModelProvider.QWEN, milvus);
        assertVectorsOf(ModelProvider.OPENAI, backup);
        verify(index).markIndexed(eq(GEN), eq(ID), anyString(), eq(1), eq(3), eq(NOW), isNull(), any());
    }

    @Test
    void whileThePrimaryModelIsDownAVersionIsPublishedWithTheBackupVectors() {
        model.failEmbeddings(ModelProvider.QWEN, ModelClientException.Kind.UNAVAILABLE);

        dispatcher.index(twoModels, pending(0));

        assertVectorsOf(ModelProvider.OPENAI, backup);
        assertThat(elasticsearch.ids()).isEqualTo(IDS);
        assertThat(milvus.ids()).as("never another model's vectors").isEmpty();
        verify(index).markIndexed(eq(GEN), eq(ID), anyString(), eq(1), eq(3), eq(NOW), eq(VectorSide.PRIMARY),
                eq(NOW.plusSeconds(2)));
        // Two slices, but the broken model is asked only once.
        assertThat(model.embeddedBy()).containsExactly(ModelProvider.QWEN, ModelProvider.OPENAI, ModelProvider.OPENAI);
    }

    @Test
    void theNextDocumentDoesNotAskTheModelThatJustFailed() {
        pauses.failed(QWEN);

        dispatcher.index(twoModels, pending(0));

        assertThat(model.embeddedBy()).containsOnly(ModelProvider.OPENAI);
        verify(index).markIndexed(eq(GEN), eq(ID), anyString(), eq(1), eq(3), eq(NOW), eq(VectorSide.PRIMARY), any());
    }

    @Test
    void withBothModelsPausedBothAreStillAsked() {
        pauses.failed(QWEN);
        pauses.failed(OPENAI);

        dispatcher.index(twoModels, pending(0));

        verify(index).markIndexed(eq(GEN), eq(ID), anyString(), eq(1), eq(3), eq(NOW), isNull(), any());
        assertThat(pauses.paused(QWEN)).as("it works again").isFalse();
    }

    @Test
    void withBothModelsDownTheVersionWaits() {
        model.failEmbeddings(ModelProvider.QWEN, ModelClientException.Kind.RATE_LIMITED);
        model.failEmbeddings(ModelProvider.OPENAI, ModelClientException.Kind.UNAVAILABLE);

        dispatcher.index(twoModels, pending(0));

        verify(index).markRetry(eq(GEN), eq(ID), anyString(), eq(1), eq(NOW.plusSeconds(2)), eq("MODEL_RATE_LIMITED"));
        verify(index, never()).markIndexed(eq(GEN), anyLong(), anyString(), anyInt(), anyInt(), any(), any(), any());
        assertThat(elasticsearch.ids()).isEmpty();
    }

    @Test
    void missingVectorsAreAddedWithoutTouchingWhatIsSearchable() {
        milvus.put(new Chunk(DOC, 1, 0, List.of(), "旧版本", 0, 3));

        dispatcher.index(twoModels, lacking(VectorSide.PRIMARY, 1));

        assertVectorsOf(ModelProvider.QWEN, milvus);
        assertThat(model.embeddedBy()).as("the other vectors are not paid for again").containsOnly(ModelProvider.QWEN);
        assertThat(elasticsearch.upserts + backup.upserts).isZero();
        verify(index).markVectorsAdded(eq(GEN), eq(ID), anyString(), eq(2));
        verify(index, never()).markIndexed(eq(GEN), anyLong(), anyString(), anyInt(), anyInt(), any(), any(), any());
    }

    @Test
    void addingMissingVectorsBacksOffWhileTheModelIsStillDown() {
        model.failEmbeddings(ModelProvider.QWEN, ModelClientException.Kind.UNAVAILABLE);

        dispatcher.index(twoModels, lacking(VectorSide.PRIMARY, 1));

        verify(index).markRetry(eq(GEN), eq(ID), anyString(), eq(2), eq(NOW.plusSeconds(4)), eq("MODEL_UNAVAILABLE"));
        verify(index, never()).markVectorsAdded(anyInt(), anyLong(), anyString(), anyInt());
    }

    @Test
    void addingMissingVectorsWaitsForThePauseWithoutCountingAnAttempt() {
        pauses.failed(QWEN);

        dispatcher.index(twoModels, lacking(VectorSide.PRIMARY, 1));

        assertThat(model.embeddedBy()).isEmpty();
        verify(index).markRetry(eq(GEN), eq(ID), anyString(), eq(1), eq(NOW.plusSeconds(30)), eq("MODEL_PAUSED"));
    }

    @Test
    void anAlteredOriginalGetsNoVectorsButStaysPublished() {
        originals.replace(DocumentIds.objectKey(DOC, HASH), "改过的原文".getBytes(StandardCharsets.UTF_8));

        dispatcher.index(twoModels, lacking(VectorSide.PRIMARY, 0));

        assertThat(milvus.ids()).isEmpty();
        verify(index).markRetry(eq(GEN), eq(ID), anyString(), eq(1), any(), eq("CONTENT_MISMATCH"));
        verify(index, never()).markFailed(eq(GEN), anyLong(), anyString(), anyInt(), anyString());
    }

    @Test
    void vectorsAddedToAVersionThatWasReplacedMeanwhileAreRemoved() {
        milvus.put(new Chunk(DOC, 3, 0, List.of(), "新版本", 0, 3));
        // Publishing v3 superseded v2 and took the lease away.
        when(index.renewLease(eq(GEN), eq(ID), anyString(), any())).thenReturn(false);
        when(index.holdsLease(eq(GEN), eq(ID), anyString())).thenReturn(false);
        when(index.findById(GEN, ID)).thenReturn(Optional.of(
                new IndexState(ID, DOC, 2, IndexStatus.SUPERSEDED, 1, NOW, null, 3, NOW, null)));

        dispatcher.index(twoModels, lacking(VectorSide.PRIMARY, 0));

        assertThat(milvus.ids()).containsExactly("contract-1:v3:0");
        verify(index, never()).markVectorsAdded(anyInt(), anyLong(), anyString(), anyInt());
    }
}
