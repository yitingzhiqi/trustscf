package io.github.yitingzhiqi.trustscf.knowledge.index;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.github.yitingzhiqi.trustscf.common.ai.ModelClientException;
import io.github.yitingzhiqi.trustscf.knowledge.FakeModelClient;
import io.github.yitingzhiqi.trustscf.knowledge.document.AnchorStatus;
import io.github.yitingzhiqi.trustscf.knowledge.document.DocumentIds;
import io.github.yitingzhiqi.trustscf.knowledge.document.DocumentRepository;
import io.github.yitingzhiqi.trustscf.knowledge.document.DocumentType;
import io.github.yitingzhiqi.trustscf.knowledge.document.DocumentVersion;
import io.github.yitingzhiqi.trustscf.knowledge.document.InMemoryObjectStore;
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

    private final IndexRepository index = mock(IndexRepository.class);
    private final DocumentRepository versions = mock(DocumentRepository.class);
    private final InMemoryObjectStore originals = new InMemoryObjectStore();
    private final FakeModelClient model = new FakeModelClient();
    private final InMemoryChunkStore milvus = new InMemoryChunkStore("milvus");
    private final InMemoryChunkStore elasticsearch = new InMemoryChunkStore("elasticsearch");
    private final IndexDispatcher dispatcher = new IndexDispatcher(index, versions, originals, model,
            List.of(milvus, elasticsearch), new MarkdownChunker(100, 20), 64, 2, Duration.ofMinutes(2),
            Duration.ofSeconds(2), Duration.ofSeconds(10), Clock.fixed(NOW, ZoneOffset.UTC),
            TransactionOperations.withoutTransaction());

    private static DocumentVersion version() {
        return new DocumentVersion(ID, DOC, 2, DocumentType.CONTRACT, "采购合同", "text/markdown", TEXT.length(), HASH,
                DocumentIds.objectKey(DOC, HASH), DocumentIds.anchorKey(DOC, 2), AnchorStatus.SUBMITTED, 1, NOW, null,
                5L, NOW, NOW);
    }

    private static IndexState pending(int attempts) {
        return new IndexState(ID, DOC, 2, IndexStatus.PENDING, attempts, NOW, null, null, null);
    }

    @BeforeEach
    void setUp() {
        originals.put(DocumentIds.objectKey(DOC, HASH), TEXT.getBytes(StandardCharsets.UTF_8), "text/markdown");
        when(versions.findById(ID)).thenReturn(Optional.of(version()));
        when(index.claim(eq(ID), eq(NOW), eq(NOW.plus(Duration.ofMinutes(2))), anyString())).thenReturn(true);
        when(index.renewLease(eq(ID), anyString(), any())).thenReturn(true);
        when(index.holdsLease(eq(ID), anyString())).thenReturn(true);
        when(index.findById(ID)).thenReturn(Optional.of(pending(1)));
    }

    @Test
    void chunksEmbedsAndWritesEveryChunkToBothStoresUnderStableIds() {
        dispatcher.index(pending(0));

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
        verify(index).markIndexed(eq(ID), anyString(), eq(1), eq(3), eq(NOW));
        verify(index).supersedeOlderIndexed(DOC, 2);
    }

    @Test
    void embedsInSlicesAndRenewsTheLeaseAfterEach() {
        dispatcher.index(pending(0));

        // 3 chunks, slices of 2: two model calls, two writes per store, two lease renewals.
        assertThat(model.embedCalls()).isEqualTo(2);
        assertThat(model.embeddedTexts()).isEqualTo(3);
        assertThat(milvus.upserts).isEqualTo(2);
        verify(index, times(2)).renewLease(eq(ID), anyString(), eq(NOW.plus(Duration.ofMinutes(2))));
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

        dispatcher.index(pending(0));

        assertThat(milvus.ids()).containsExactly("contract-1:v2:0", "contract-1:v2:1", "contract-1:v2:2",
                "contract-2:v1:0");
    }

    @Test
    void reindexingTheSameVersionWritesTheSameChunksAgain() {
        dispatcher.index(pending(0));
        var before = milvus.ids();
        dispatcher.index(pending(1));

        assertThat(milvus.ids()).isEqualTo(before);
        assertThat(elasticsearch.ids()).isEqualTo(before);
    }

    @Test
    void skipsAVersionThatANewerIndexedOneReplacesAndRemovesWhatItMayHaveWritten() {
        milvus.put(new Chunk(DOC, 2, 0, List.of(), "崩溃前写下的片", 0, 7));
        when(index.hasNewerIndexed(DOC, 2)).thenReturn(true);

        dispatcher.index(pending(0));

        verify(index).markSuperseded(eq(ID), anyString(), eq(1));
        assertThat(model.embedCalls()).isZero();
        assertThat(milvus.ids()).isEmpty();
    }

    @Test
    void aNewerVersionThatIsOnlyPendingDoesNotStopThisOne() {
        // v3 imported but not indexed yet: v2 must still be published, or the document would have nothing searchable.
        milvus.put(new Chunk(DOC, 1, 0, List.of(), "上一个已建索引的版本", 0, 10));

        dispatcher.index(pending(0));

        verify(index).markIndexed(eq(ID), anyString(), eq(1), eq(3), eq(NOW));
        assertThat(milvus.ids()).allMatch(id -> id.startsWith("contract-1:v2:"));
    }

    @Test
    void takesItsChunksBackWhenANewerVersionGetsIndexedWhileIndexing() {
        milvus.put(new Chunk(DOC, 3, 0, List.of(), "新版本", 0, 3));
        when(index.hasNewerIndexed(DOC, 2)).thenReturn(false, true);

        dispatcher.index(pending(0));

        assertThat(milvus.ids()).as("only v3 stays").containsExactly("contract-1:v3:0");
        assertThat(elasticsearch.ids()).isEmpty();
        verify(index).markSuperseded(eq(ID), anyString(), eq(1));
        verify(index, never()).markIndexed(anyLong(), anyString(), anyInt(), anyInt(), any());
    }

    @Test
    void anIndexerThatLostItsLeaseTouchesNothingTheNewOwnerPublished() {
        // Another indexer took over after our lease expired and already published v2, removing v1.
        milvus.put(new Chunk(DOC, 1, 0, List.of(), "旧版本", 0, 3));
        when(index.renewLease(eq(ID), anyString(), any())).thenReturn(false);

        dispatcher.index(pending(0));

        assertThat(milvus.ids()).as("no delete at all").contains("contract-1:v1:0", "contract-1:v2:0");
        verify(index, never()).markIndexed(anyLong(), anyString(), anyInt(), anyInt(), any());
        verify(index, never()).markSuperseded(anyLong(), anyString(), anyInt());
    }

    @Test
    void anIndexerThatLostItsLeaseJustBeforePublishingDoesNotPublish() {
        milvus.put(new Chunk(DOC, 1, 0, List.of(), "旧版本", 0, 3));
        when(index.holdsLease(eq(ID), anyString())).thenReturn(false);

        dispatcher.index(pending(0));

        assertThat(milvus.ids()).contains("contract-1:v1:0");
        verify(index, never()).markIndexed(anyLong(), anyString(), anyInt(), anyInt(), any());
    }

    @Test
    void everyStateChangeCarriesTheTokenTheLeaseWasClaimedWith() {
        var token = org.mockito.ArgumentCaptor.forClass(String.class);
        dispatcher.index(pending(0));

        verify(index).claim(eq(ID), eq(NOW), any(), token.capture());
        verify(index).markIndexed(ID, token.getValue(), 1, 3, NOW);
        verify(index, times(2)).renewLease(eq(ID), eq(token.getValue()), any());
    }

    @Test
    void doesNothingWithoutTheLease() {
        when(index.claim(anyLong(), any(), any(), anyString())).thenReturn(false);

        dispatcher.index(pending(0));

        assertThat(model.embedCalls()).isZero();
        verify(index, never()).markRetry(anyLong(), anyString(), anyInt(), any(), anyString());
    }

    @Test
    void aMissingOriginalFailsForGood() {
        originals.delete(DocumentIds.objectKey(DOC, HASH));

        dispatcher.index(pending(0));

        verify(index).markFailed(eq(ID), anyString(), eq(1), eq("ORIGINAL_MISSING"));
        assertThat(model.embedCalls()).isZero();
    }

    @Test
    void anAlteredOriginalIsNeverIndexed() {
        originals.replace(DocumentIds.objectKey(DOC, HASH), "# 采购合同\n\n- 单价：1 元/吨\n".getBytes(StandardCharsets.UTF_8));

        dispatcher.index(pending(0));

        verify(index).markFailed(eq(ID), anyString(), eq(1), eq("CONTENT_MISMATCH"));
        assertThat(milvus.ids()).isEmpty();
    }

    @Test
    void aModelOutageRetriesWithGrowingBackoff() {
        model.fail(ModelClientException.Kind.UNAVAILABLE);

        dispatcher.index(pending(2));

        // Third attempt: 2s * 2^2 = 8s.
        verify(index).markRetry(eq(ID), anyString(), eq(3), eq(NOW.plusSeconds(8)), eq("MODEL_UNAVAILABLE"));
        verify(index, never()).markFailed(anyLong(), anyString(), anyInt(), anyString());
    }

    @Test
    void aMissingModelKeyWaitsForTheKeyInsteadOfFailing() {
        model.fail(ModelClientException.Kind.NOT_CONFIGURED);

        dispatcher.index(pending(9));

        verify(index).markRetry(eq(ID), anyString(), eq(10), eq(NOW.plusSeconds(10)), eq("MODEL_NOT_CONFIGURED"));
    }

    @Test
    void aStoreOutageRetries() {
        elasticsearch.setDown(true);

        dispatcher.index(pending(0));

        verify(index).markRetry(eq(ID), anyString(), eq(1), eq(NOW.plusSeconds(2)), eq("ELASTICSEARCH_UNAVAILABLE"));
        verify(index, never()).markIndexed(anyLong(), anyString(), anyInt(), anyInt(), any());
    }

    @Test
    void anObjectStoreOutageRetries() {
        originals.setDown(true);

        dispatcher.index(pending(0));

        verify(index).markRetry(eq(ID), anyString(), eq(1), eq(NOW.plusSeconds(2)), eq("STORAGE_UNAVAILABLE"));
    }

    @Test
    void indexDueWorksThroughTheDueVersions() {
        when(index.findDue(NOW, 5)).thenReturn(List.of(pending(0)));

        assertThat(dispatcher.indexDue(5)).isEqualTo(1);
        verify(index).markIndexed(eq(ID), anyString(), eq(1), eq(3), eq(NOW));
    }
}
