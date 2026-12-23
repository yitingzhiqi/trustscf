package io.github.yitingzhiqi.trustscf.knowledge.index;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.github.yitingzhiqi.trustscf.common.core.error.BusinessException;
import io.github.yitingzhiqi.trustscf.knowledge.KnowledgeErrorCode;
import io.github.yitingzhiqi.trustscf.knowledge.index.IndexGenerations.Rebuild.Outcome;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.transaction.support.TransactionOperations;

/** Which rebuilds, switches and drops are allowed, and what they do (T617). The SQL is covered by IndexRebuildIT. */
class IndexGenerationsTest {

    private static final Instant NOW = Instant.parse("2026-12-22T08:00:00Z");
    private static final IndexProperties PROPERTIES = new IndexProperties("dev",
            new IndexProperties.Chunking(500, 80, 200), new IndexProperties.Embedding(1024, 20,
                    "qwen/text-embedding-v4", "", Duration.ofSeconds(30)),
            new IndexProperties.Milvus("http://milvus", null, Duration.ofSeconds(1), Duration.ofSeconds(1)),
            new IndexProperties.Elasticsearch("http://es", "elastic", null, Duration.ofSeconds(1),
                    Duration.ofSeconds(1)),
            new IndexProperties.Dispatch(true, Duration.ofSeconds(2), 5, Duration.ofMinutes(5), Duration.ofSeconds(2),
                    Duration.ofMinutes(5)), Duration.ofMinutes(2));
    private static final IndexSpec CONFIGURED = new IndexSpec(IndexRules.VERSION, 1024, 500, 80, 200,
            "qwen/text-embedding-v4", null);
    private static final IndexSpec OLD = new IndexSpec(IndexRules.VERSION, 1024, 400, 80, 200,
            "qwen/text-embedding-v4", null);

    private final IndexGenerationRepository repository = mock(IndexGenerationRepository.class);
    private final IndexRepository index = mock(IndexRepository.class);
    private final MilvusChunkStore milvus = mock(MilvusChunkStore.class);
    private final MilvusChunkStore backup = mock(MilvusChunkStore.class);
    private final ElasticsearchChunkStore elasticsearch = mock(ElasticsearchChunkStore.class);
    private final IndexGenerations generations = new IndexGenerations(repository, index,
            new IndexStores(g -> new IndexStores.Stores(milvus,
                    g.spec().backupVectorModel() == null ? null : backup, elasticsearch)), PROPERTIES,
            Clock.fixed(NOW, ZoneOffset.UTC), TransactionOperations.withoutTransaction());

    private static IndexGeneration generation(int id, GenerationStatus status, IndexSpec spec) {
        return new IndexGeneration(id, status, spec, "c" + id, "i" + id, "ops-1", NOW, null, null, null, NOW.minusSeconds(120),
                null);
    }

    private void existing(IndexGeneration... all) {
        when(repository.findAll()).thenReturn(List.of(all));
        when(repository.lockAll()).thenReturn(List.of(all));
        when(repository.findActive()).thenReturn(
                List.of(all).stream().filter(g -> g.status() == GenerationStatus.ACTIVE).findFirst());
    }

    private static void refused(ThrowingCallable call, KnowledgeErrorCode code) {
        assertThatThrownBy(call).isInstanceOfSatisfying(BusinessException.class,
                e -> assertThat(e.errorCode()).isEqualTo(code));
    }

    private IndexGeneration firstGeneration() {
        when(repository.findActive()).thenReturn(Optional.empty())
                .thenReturn(Optional.of(generation(1, GenerationStatus.ACTIVE, CONFIGURED)));
        generations.active();
        var first = ArgumentCaptor.forClass(IndexGeneration.class);
        verify(repository).insertFirst(first.capture());
        return first.getValue();
    }

    @Test
    void theFirstGenerationKeepsTheNamesUsedBefore() {
        IndexGeneration first = firstGeneration();

        assertThat(first.id()).isEqualTo(1);
        assertThat(first.status()).isEqualTo(GenerationStatus.ACTIVE);
        assertThat(first.spec()).isEqualTo(CONFIGURED);
        assertThat(first.vectorCollection()).isEqualTo("dev_trustscf_kn_chunks_1024");
        assertThat(first.keywordIndex()).isEqualTo("dev-trustscf-kn-chunks");
    }

    @Test
    void anIndexThatPredatesGenerationsCountsAsOutdated() {
        when(index.hasIndexed(1)).thenReturn(true);

        assertThat(firstGeneration().spec()).isEqualTo(CONFIGURED.withRulesVersion(0)).isNotEqualTo(CONFIGURED);
    }

    @Test
    void rebuildingAnOutdatedIndexCreatesAStandbyUnderNewNames() {
        existing(generation(1, GenerationStatus.DROPPED, OLD), generation(2, GenerationStatus.ACTIVE, OLD));

        var rebuild = generations.rebuild("ops-1");

        assertThat(rebuild.outcome()).isEqualTo(Outcome.STARTED);
        assertThat(rebuild.generation()).isEqualTo(new IndexGeneration(3, GenerationStatus.STANDBY, CONFIGURED,
                "dev_trustscf_kn_chunks_1024_g3", "dev-trustscf-kn-chunks-g3", "ops-1", NOW, null, null, null, null,
                null));
        verify(repository).insert(rebuild.generation());
        verify(repository, never()).activate(anyInt(), anyString(), any());
    }

    @Test
    void rebuildingAnUpToDateIndexDoesNothing() {
        existing(generation(1, GenerationStatus.ACTIVE, CONFIGURED));

        assertThat(generations.rebuild("ops-1").outcome()).isEqualTo(Outcome.UP_TO_DATE);
        verify(repository, never()).insert(any());
    }

    @Test
    void repeatingARebuildResumesItAndRetriesWhatFailed() {
        existing(generation(1, GenerationStatus.ACTIVE, OLD), generation(2, GenerationStatus.STANDBY, CONFIGURED));

        var rebuild = generations.rebuild("ops-1");

        assertThat(rebuild.outcome()).isEqualTo(Outcome.RESUMED);
        assertThat(rebuild.generation().id()).isEqualTo(2);
        verify(index).requeueFailed(2, NOW);
        verify(repository, never()).insert(any());
    }

    @Test
    void aRebuildNeverReplacesTheRollbackCopy() {
        existing(generation(1, GenerationStatus.STANDBY, OLD.withRulesVersion(0)),
                generation(2, GenerationStatus.ACTIVE, OLD));

        refused(() -> generations.rebuild("ops-1"), KnowledgeErrorCode.INDEX_STANDBY_EXISTS);
        verify(repository, never()).insert(any());
        verify(repository, never()).markDropping(anyInt(), any(), any());
    }

    @Test
    void switchesOnlyToAGenerationThatLosesNothing() {
        existing(generation(1, GenerationStatus.ACTIVE, OLD), generation(2, GenerationStatus.STANDBY, CONFIGURED));
        when(index.behind(2, 1)).thenReturn(List.of("contract-1")).thenReturn(List.of());

        assertThatThrownBy(() -> generations.activate(2, "ops-1")).hasMessageContaining("contract-1");
        verify(repository, never()).activate(anyInt(), any(), any());

        generations.activate(2, "ops-1");
        verify(repository).activate(2, "ops-1", NOW);
    }

    @Test
    void activatingTheActiveGenerationAgainChangesNothing() {
        existing(generation(1, GenerationStatus.ACTIVE, OLD));

        assertThat(generations.activate(1, "ops-1").id()).isEqualTo(1);
        verify(repository, never()).activate(anyInt(), any(), any());
    }

    @Test
    void aDroppedOrUnknownGenerationCannotBeActivated() {
        existing(generation(1, GenerationStatus.DROPPING, OLD), generation(2, GenerationStatus.ACTIVE, OLD));

        refused(() -> generations.activate(1, "ops-1"), KnowledgeErrorCode.INDEX_GENERATION_STATE);
        refused(() -> generations.activate(9, "ops-1"), KnowledgeErrorCode.INDEX_GENERATION_NOT_FOUND);
    }

    @Test
    void theActiveGenerationCannotBeDropped() {
        existing(generation(1, GenerationStatus.STANDBY, OLD), generation(2, GenerationStatus.ACTIVE, OLD));

        refused(() -> generations.drop(2, "ops-1"), KnowledgeErrorCode.INDEX_GENERATION_STATE);
        generations.drop(1, "ops-1");
        verify(repository).markDropping(1, "ops-1", NOW);
    }

    @Test
    void theStoresAreDeletedAfterTheGracePeriod() {
        existing(generation(1, GenerationStatus.DROPPING, OLD), generation(2, GenerationStatus.ACTIVE, OLD));

        generations.finishDrops();
        verify(milvus).drop();
        verify(elasticsearch).drop();
        verify(index).deleteGeneration(1);
        verify(repository).markDropped(1, NOW);
    }

    @Test
    void theBackupCollectionIsDeletedToo() {
        var spec = withBackup("openai/text-embedding-3-large");
        existing(generation(1, GenerationStatus.DROPPING, spec), generation(2, GenerationStatus.ACTIVE, OLD));

        generations.finishDrops();

        verify(milvus).drop();
        verify(backup).drop();
        verify(repository).markDropped(1, NOW);
    }

    private static IndexSpec withBackup(String model) {
        var e = PROPERTIES.embedding();
        return IndexSpec.configured(new IndexProperties(PROPERTIES.env(), PROPERTIES.chunking(),
                new IndexProperties.Embedding(e.dimensions(), e.sliceSize(), e.model(), model, e.pauseAfterFailure()),
                PROPERTIES.milvus(), PROPERTIES.elasticsearch(), PROPERTIES.dispatch(), PROPERTIES.dropGrace()));
    }

    @Test
    void addingABackupModelMakesTheIndexOutdated() {
        assertThat(IndexSpec.configured(PROPERTIES)).isEqualTo(CONFIGURED);
        assertThat(withBackup("openai/text-embedding-3-large")).isNotEqualTo(CONFIGURED)
                .satisfies(s -> assertThat(s.backupVectorModel()).isEqualTo("openai/text-embedding-3-large"));
        assertThatThrownBy(() -> withBackup("qwen/text-embedding-v4")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> withBackup("text-embedding-3-large")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void theStoresStayForTheSearchesThatStartedBeforeTheSwitch() {
        var justRequested = new IndexGeneration(1, GenerationStatus.DROPPING, OLD, "c1", "i1", "ops-1", NOW, null, null,
                "ops-1", NOW.minusSeconds(119), null);
        existing(justRequested, generation(2, GenerationStatus.ACTIVE, OLD));

        generations.finishDrops();

        verifyNoInteractions(milvus, elasticsearch);
        verify(repository, never()).markDropped(anyInt(), any());
    }

    @Test
    void aStoreThatIsDownLeavesTheDropForTheNextRun() {
        existing(generation(1, GenerationStatus.DROPPING, OLD), generation(2, GenerationStatus.ACTIVE, OLD));
        doThrow(new IndexUnavailableException("ELASTICSEARCH_UNAVAILABLE", "down", null)).when(elasticsearch).drop();

        generations.finishDrops();

        verify(repository, never()).markDropped(anyInt(), any());
        verify(index, never()).deleteGeneration(anyInt());
    }

    @Test
    void theIndexerFillsTheActiveGenerationFirst() {
        existing(generation(1, GenerationStatus.STANDBY, OLD), generation(2, GenerationStatus.DROPPED, OLD),
                generation(3, GenerationStatus.ACTIVE, CONFIGURED));

        assertThat(generations.writable()).extracting(IndexGeneration::id).containsExactly(3, 1);
    }
}
