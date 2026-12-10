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

class IndexDispatcherTest {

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
    private static final String HASH = Digest.sha256(TEXT.getBytes(StandardCharsets.UTF_8)).toHex();

    private final IndexRepository index = mock(IndexRepository.class);
    private final DocumentRepository versions = mock(DocumentRepository.class);
    private final InMemoryObjectStore originals = new InMemoryObjectStore();
    private final FakeModelClient model = new FakeModelClient();
    private final InMemoryChunkStore milvus = new InMemoryChunkStore("milvus");
    private final InMemoryChunkStore elasticsearch = new InMemoryChunkStore("elasticsearch");
    private final IndexDispatcher dispatcher = new IndexDispatcher(index, versions, originals, model,
            List.of(milvus, elasticsearch), new MarkdownChunker(100, 20), 64, 2, Duration.ofMinutes(2),
            Duration.ofSeconds(2), Duration.ofSeconds(10), Clock.fixed(NOW, ZoneOffset.UTC));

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
        when(index.claim(ID, NOW, NOW.plus(Duration.ofMinutes(2)))).thenReturn(true);
        when(index.renewLease(eq(ID), any())).thenReturn(true);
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
                IndexDispatcher.embeddingInput(version(), first.chunk()), 64))).isTrue();
        verify(index).markIndexed(ID, 1, 3, NOW);
        verify(index).supersedeOlder(DOC, 2);
    }

    @Test
    void embedsInSlicesAndRenewsTheLeaseAfterEach() {
        dispatcher.index(pending(0));

        // 3 chunks, slices of 2: two model calls, two writes per store, two lease renewals.
        assertThat(model.embedCalls()).isEqualTo(2);
        assertThat(model.embeddedTexts()).isEqualTo(3);
        assertThat(milvus.upserts).isEqualTo(2);
        verify(index, times(2)).renewLease(ID, NOW.plus(Duration.ofMinutes(2)));
    }

    @Test
    void theEmbeddedTextCarriesTitleAndHeadingsButTheChunkKeepsTheOriginalCharacters() {
        Chunk c = new Chunk(DOC, 2, 0, List.of("采购合同", "第二条 付款"), "- 单价：8600 元/吨", 0, 13);
        assertThat(IndexDispatcher.embeddingInput(version(), c)).isEqualTo("采购合同 / 第二条 付款\n- 单价：8600 元/吨");
        Chunk preface = new Chunk(DOC, 2, 0, List.of(), "前言", 0, 2);
        assertThat(IndexDispatcher.embeddingInput(version(), preface)).isEqualTo("采购合同\n前言");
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
    void skipsAVersionThatANewerOneAlreadyReplaces() {
        when(index.hasNewerVersion(DOC, 2)).thenReturn(true);

        dispatcher.index(pending(0));

        verify(index).markSuperseded(ID, 1);
        assertThat(model.embedCalls()).isZero();
        assertThat(milvus.ids()).isEmpty();
    }

    @Test
    void takesItsChunksBackWhenANewerVersionArrivesWhileIndexing() {
        when(index.hasNewerVersion(DOC, 2)).thenReturn(false, true);

        dispatcher.index(pending(0));

        assertThat(milvus.ids()).isEmpty();
        assertThat(elasticsearch.ids()).isEmpty();
        verify(index).markSuperseded(ID, 1);
        verify(index, never()).markIndexed(anyLong(), anyInt(), anyInt(), any());
    }

    @Test
    void takesItsChunksBackWhenTheLeaseIsLostToASupersede() {
        when(index.renewLease(eq(ID), any())).thenReturn(false);

        dispatcher.index(pending(0));

        assertThat(milvus.ids()).isEmpty();
        verify(index, never()).markIndexed(anyLong(), anyInt(), anyInt(), any());
    }

    @Test
    void doesNothingWithoutTheLease() {
        when(index.claim(anyLong(), any(), any())).thenReturn(false);

        dispatcher.index(pending(0));

        assertThat(model.embedCalls()).isZero();
        verify(index, never()).markRetry(anyLong(), anyInt(), any(), anyString());
    }

    @Test
    void aMissingOriginalFailsForGood() {
        originals.delete(DocumentIds.objectKey(DOC, HASH));

        dispatcher.index(pending(0));

        verify(index).markFailed(ID, 1, "ORIGINAL_MISSING");
        assertThat(model.embedCalls()).isZero();
    }

    @Test
    void anAlteredOriginalIsNeverIndexed() {
        originals.replace(DocumentIds.objectKey(DOC, HASH), "# 采购合同\n\n- 单价：1 元/吨\n".getBytes(StandardCharsets.UTF_8));

        dispatcher.index(pending(0));

        verify(index).markFailed(ID, 1, "CONTENT_MISMATCH");
        assertThat(milvus.ids()).isEmpty();
    }

    @Test
    void aModelOutageRetriesWithGrowingBackoff() {
        model.fail(ModelClientException.Kind.UNAVAILABLE);

        dispatcher.index(pending(2));

        // Third attempt: 2s * 2^2 = 8s.
        verify(index).markRetry(ID, 3, NOW.plusSeconds(8), "MODEL_UNAVAILABLE");
        verify(index, never()).markFailed(anyLong(), anyInt(), anyString());
    }

    @Test
    void aMissingModelKeyWaitsForTheKeyInsteadOfFailing() {
        model.fail(ModelClientException.Kind.NOT_CONFIGURED);

        dispatcher.index(pending(9));

        verify(index).markRetry(ID, 10, NOW.plusSeconds(10), "MODEL_NOT_CONFIGURED");
    }

    @Test
    void aStoreOutageRetries() {
        elasticsearch.setDown(true);

        dispatcher.index(pending(0));

        verify(index).markRetry(ID, 1, NOW.plusSeconds(2), "ELASTICSEARCH_UNAVAILABLE");
        verify(index, never()).markIndexed(anyLong(), anyInt(), anyInt(), any());
    }

    @Test
    void anObjectStoreOutageRetries() {
        originals.setDown(true);

        dispatcher.index(pending(0));

        verify(index).markRetry(ID, 1, NOW.plusSeconds(2), "STORAGE_UNAVAILABLE");
    }

    @Test
    void indexDueWorksThroughTheDueVersions() {
        when(index.findDue(NOW, 5)).thenReturn(List.of(pending(0)));

        assertThat(dispatcher.indexDue(5)).isEqualTo(1);
        verify(index).markIndexed(ID, 1, 3, NOW);
    }
}
