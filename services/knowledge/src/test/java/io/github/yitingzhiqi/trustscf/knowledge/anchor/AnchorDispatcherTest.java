package io.github.yitingzhiqi.trustscf.knowledge.anchor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.github.yitingzhiqi.trustscf.knowledge.document.AnchorStatus;
import io.github.yitingzhiqi.trustscf.knowledge.document.DocumentRepository;
import io.github.yitingzhiqi.trustscf.knowledge.document.DocumentType;
import io.github.yitingzhiqi.trustscf.knowledge.document.DocumentVersion;
import io.github.yitingzhiqi.trustscf.ledger.api.AnchorRequest;
import io.github.yitingzhiqi.trustscf.ledger.api.Digest;
import io.github.yitingzhiqi.trustscf.ledger.api.LedgerUnavailableException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class AnchorDispatcherTest {

    private static final Instant NOW = Instant.parse("2026-12-10T08:00:00Z");
    private static final String HASH = Digest.sha256("doc".getBytes(StandardCharsets.UTF_8)).toHex();

    private final DocumentRepository repo = mock(DocumentRepository.class);
    private final LedgerClient ledger = mock(LedgerClient.class);
    private final AnchorDispatcher dispatcher = new AnchorDispatcher(repo, ledger, Duration.ofSeconds(2),
            Duration.ofSeconds(10), Duration.ofSeconds(30), Clock.fixed(NOW, ZoneOffset.UTC));

    private static DocumentVersion pending(int attempts) {
        return new DocumentVersion(3, "contract-1", 2, DocumentType.CONTRACT, "t", "text/markdown", 3, HASH,
                "documents/contract-1/" + HASH, "DOC:contract-1:v2", AnchorStatus.PENDING, attempts, NOW, null, null,
                NOW, null);
    }

    @Test
    void handsTheVersionKeyAndHashToTheLedgerAndRecordsTheMessage() {
        when(repo.claimForAnchoring(3, NOW, NOW.plusSeconds(30))).thenReturn(true);
        when(ledger.submitAnchor(any())).thenReturn(77L);
        when(repo.findById(3)).thenReturn(Optional.of(pending(0)));

        dispatcher.dispatch(pending(0));

        var sent = ArgumentCaptor.forClass(AnchorRequest.class);
        verify(ledger).submitAnchor(sent.capture());
        assertThat(sent.getValue().businessKey().value()).isEqualTo("DOC:contract-1:v2");
        assertThat(sent.getValue().hash().toHex()).isEqualTo(HASH);
        verify(repo).markSubmitted(3, 1, 77L, NOW);
    }

    @Test
    void doesNothingWithoutTheLease() {
        when(repo.claimForAnchoring(anyLong(), any(), any())).thenReturn(false);
        when(repo.findById(3)).thenReturn(Optional.of(pending(0)));

        dispatcher.dispatch(pending(0));

        verifyNoInteractions(ledger);
    }

    @Test
    void anOutageSchedulesTheNextAttemptWithGrowingBackoff() {
        when(repo.claimForAnchoring(anyLong(), any(), any())).thenReturn(true);
        when(ledger.submitAnchor(any())).thenThrow(new LedgerUnavailableException("down", null));
        when(repo.findById(3)).thenReturn(Optional.of(pending(3)));

        dispatcher.dispatch(pending(2));

        // Third attempt: 2s * 2^2 = 8s.
        verify(repo).markRetry(3, 3, NOW.plusSeconds(8), "LEDGER_UNAVAILABLE");
        verify(repo, never()).markSubmitted(anyLong(), anyInt(), anyLong(), any());
    }

    @Test
    void aFinalRefusalIsRecordedAndNotRetried() {
        when(repo.claimForAnchoring(anyLong(), any(), any())).thenReturn(true);
        when(ledger.submitAnchor(any())).thenThrow(new LedgerRejectedException("LEDGER.HASH_CONFLICT", "409"));
        when(repo.findById(3)).thenReturn(Optional.of(pending(1)));

        dispatcher.dispatch(pending(0));

        verify(repo).markRejected(3, 1, "LEDGER.HASH_CONFLICT");
        verify(repo, never()).markRetry(anyLong(), anyInt(), any(), anyString());
    }

    @Test
    void dispatchDueReportsHowManyWereDue() {
        when(repo.findDueForAnchoring(NOW, 5)).thenReturn(List.of(pending(0), pending(0)));
        when(repo.claimForAnchoring(anyLong(), any(), any())).thenReturn(false);

        assertThat(dispatcher.dispatchDue(5)).isEqualTo(2);
    }

    @Test
    void backoffDoublesAndIsCapped() {
        var backoff = new AnchorBackoff(Duration.ofSeconds(2), Duration.ofSeconds(10));
        assertThat(backoff.after(1)).isEqualTo(Duration.ofSeconds(2));
        assertThat(backoff.after(2)).isEqualTo(Duration.ofSeconds(4));
        assertThat(backoff.after(4)).isEqualTo(Duration.ofSeconds(10));
        assertThat(backoff.after(1000)).isEqualTo(Duration.ofSeconds(10));
    }
}
