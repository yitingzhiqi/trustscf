package io.github.yitingzhiqi.trustscf.knowledge.document;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.github.yitingzhiqi.trustscf.common.core.error.BusinessException;
import io.github.yitingzhiqi.trustscf.knowledge.KnowledgeErrorCode;
import io.github.yitingzhiqi.trustscf.knowledge.storage.StorageUnavailableException;
import io.github.yitingzhiqi.trustscf.ledger.api.Digest;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;

/** Versioning and replay rules against a mocked table; the real unique keys are exercised in KnowledgeIT. */
class DocumentImportServiceTest {

    private static final Instant NOW = Instant.parse("2026-12-10T08:00:00Z");
    private static final byte[] CONTENT = "# 合同\n".getBytes(StandardCharsets.UTF_8);
    private static final String HASH = Digest.sha256(CONTENT).toHex();

    private final DocumentRepository repo = mock(DocumentRepository.class);
    private final InMemoryObjectStore store = new InMemoryObjectStore();
    private final DocumentImportService service =
            new DocumentImportService(repo, store, Clock.fixed(NOW, ZoneOffset.UTC));

    private static ImportCommand command() {
        return new ImportCommand("contract-1", DocumentType.CONTRACT, "  采购合同 ", "text/markdown", CONTENT);
    }

    private static DocumentVersion row(long id, int version) {
        return new DocumentVersion(id, "contract-1", version, DocumentType.CONTRACT, "采购合同", "text/markdown",
                CONTENT.length, HASH, DocumentIds.objectKey("contract-1", HASH),
                DocumentIds.anchorKey("contract-1", version), AnchorStatus.PENDING, 0, NOW, null, null, NOW, null);
    }

    @Test
    void newContentIsStoredUnderItsHashThenRecordedAsTheNextVersion() {
        when(repo.findByContent("contract-1", HASH)).thenReturn(Optional.empty());
        when(repo.latestVersion("contract-1")).thenReturn(2);
        when(repo.insert("contract-1", 3, DocumentType.CONTRACT, "采购合同", "text/markdown", CONTENT.length, HASH, NOW))
                .thenReturn(9L);
        when(repo.findById(9L)).thenReturn(Optional.of(row(9, 3)));

        var imported = service.importVersion(command());

        assertThat(imported.created()).isTrue();
        assertThat(imported.version().version()).isEqualTo(3);
        assertThat(store.get("documents/contract-1/" + HASH)).hasValueSatisfying(b -> assertThat(b).isEqualTo(CONTENT));
    }

    @Test
    void knownContentIsAReplayAndTouchesNeitherStoreNorTable() {
        when(repo.findByContent("contract-1", HASH)).thenReturn(Optional.of(row(4, 1)));

        var imported = service.importVersion(command());

        assertThat(imported.created()).isFalse();
        assertThat(imported.version().version()).isEqualTo(1);
        assertThat(store.puts()).isZero();
        verify(repo, never()).insert(anyString(), anyInt(), any(), anyString(), anyString(), anyLong(), anyString(),
                any());
    }

    @Test
    void losingTheRaceToTheSameContentIsAReplay() {
        Optional<DocumentVersion> raced = Optional.of(row(5, 1));
        when(repo.findByContent("contract-1", HASH)).thenReturn(Optional.empty()).thenReturn(raced);
        when(repo.latestVersion("contract-1")).thenReturn(0);
        when(repo.insert(anyString(), anyInt(), any(), anyString(), anyString(), anyLong(), anyString(), any()))
                .thenThrow(new DuplicateKeyException("uk_kn_document_content"));

        var imported = service.importVersion(command());

        assertThat(imported.created()).isFalse();
        assertThat(imported.version().id()).isEqualTo(5);
    }

    @Test
    void losingTheVersionNumberToOtherContentTakesTheNextOne() {
        when(repo.findByContent("contract-1", HASH)).thenReturn(Optional.empty());
        when(repo.latestVersion("contract-1")).thenReturn(0, 1);
        when(repo.insert(eq("contract-1"), eq(1), any(), anyString(), anyString(), anyLong(), anyString(), any()))
                .thenThrow(new DuplicateKeyException("uk_kn_document_version"));
        when(repo.insert(eq("contract-1"), eq(2), any(), anyString(), anyString(), anyLong(), anyString(), any()))
                .thenReturn(11L);
        when(repo.findById(11L)).thenReturn(Optional.of(row(11, 2)));

        assertThat(service.importVersion(command()).version().version()).isEqualTo(2);
    }

    @Test
    void endlessContentionGivesUpWithARetryableConflict() {
        when(repo.findByContent("contract-1", HASH)).thenReturn(Optional.empty());
        when(repo.latestVersion("contract-1")).thenReturn(0);
        when(repo.insert(anyString(), anyInt(), any(), anyString(), anyString(), anyLong(), anyString(), any()))
                .thenThrow(new DuplicateKeyException("uk_kn_document_version"));

        assertThatThrownBy(() -> service.importVersion(command()))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.errorCode()).isEqualTo(KnowledgeErrorCode.VERSION_CONTENDED));
    }

    @Test
    void aStoreOutageStopsTheImportBeforeAnyRowIsWritten() {
        when(repo.findByContent("contract-1", HASH)).thenReturn(Optional.empty());
        store.setDown(true);

        assertThatThrownBy(() -> service.importVersion(command())).isInstanceOf(StorageUnavailableException.class);
        verify(repo, never()).insert(anyString(), anyInt(), any(), anyString(), anyString(), anyLong(), anyString(),
                any());
    }
}
