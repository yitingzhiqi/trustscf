package io.github.yitingzhiqi.trustscf.scf.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.github.yitingzhiqi.trustscf.ledger.api.AnchorRequest;
import io.github.yitingzhiqi.trustscf.ledger.api.BusinessKey;
import io.github.yitingzhiqi.trustscf.ledger.api.Digest;
import io.github.yitingzhiqi.trustscf.ledger.api.LedgerUnavailableException;
import io.github.yitingzhiqi.trustscf.ledger.api.ReceivableState;
import io.github.yitingzhiqi.trustscf.ledger.api.StateChangeRequest;
import io.github.yitingzhiqi.trustscf.scf.MutableClock;
import io.github.yitingzhiqi.trustscf.scf.outbox.OutboxMessage.DeliveryType;
import io.github.yitingzhiqi.trustscf.scf.outbox.OutboxMessage.Status;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class OutboxDispatcherTest {

    private static final Duration LEASE = Duration.ofSeconds(60);

    private final LedgerOutboxRepository outbox = mock(LedgerOutboxRepository.class);
    private final LedgerClient ledger = mock(LedgerClient.class);
    private final MutableClock clock = new MutableClock();
    private final OutboxDispatcher dispatcher = new OutboxDispatcher(outbox, ledger,
            new OutboxBackoff(Duration.ofSeconds(2), Duration.ofMinutes(5)), LEASE, clock);

    private static OutboxMessage row(long id, int attempts, long generation) {
        return new OutboxMessage(id, "RCV-1", DeliveryType.STATE_CHANGE, ReceivableState.CREATED,
                ReceivableState.CONFIRMED, null, Status.PENDING, attempts, generation, Instant.EPOCH, null, null,
                null, Instant.EPOCH);
    }

    @Test
    void retriesAnAnchorWithTheSameKeyAndHashAndRecordsDelivery() {
        Instant now = clock.instant();
        String key = "FIN-1:DISBURSED";
        var hash = Digest.ofHex("ab".repeat(32));
        var pending = new OutboxMessage(7, key, DeliveryType.ANCHOR, null, null, hash, Status.PENDING,
                0, 2, now, null, null, null, now);
        var retried = new OutboxMessage(7, key, DeliveryType.ANCHOR, null, null, hash, Status.PENDING,
                1, 3, now.plusSeconds(2), "LEDGER_UNAVAILABLE", null, null, now);
        when(outbox.claim(anyLong(), anyLong(), any(), any())).thenReturn(true);
        when(ledger.submitAnchor(any())).thenThrow(new LedgerUnavailableException("down", null)).thenReturn(42L);

        assertThat(dispatcher.dispatch(pending)).isFalse();
        verify(outbox).reschedule(7, 3, now.plusSeconds(2), "LEDGER_UNAVAILABLE", "down", now);
        clock.advance(Duration.ofSeconds(2));
        when(outbox.markDelivered(7, 4, 42, clock.instant())).thenReturn(true);
        assertThat(dispatcher.dispatch(retried)).isTrue();

        verify(ledger, times(2)).submitAnchor(new AnchorRequest(BusinessKey.of(key), hash));
        verify(ledger, never()).submitStateChange(any());
        verify(outbox).markDelivered(7, 4, 42, clock.instant());
    }

    @Test
    void deliversWithARequestIdDerivedFromTheRowId() {
        when(outbox.claim(7, 3, clock.instant(), clock.instant().plus(LEASE))).thenReturn(true);
        when(ledger.submitStateChange(any())).thenReturn(42L);
        when(outbox.markDelivered(7, 4, 42, clock.instant())).thenReturn(true);

        assertThat(dispatcher.dispatch(row(7, 0, 3))).isTrue();

        var sent = ArgumentCaptor.forClass(StateChangeRequest.class);
        verify(ledger).submitStateChange(sent.capture());
        assertThat(sent.getValue().requestId().value()).isEqualTo("scf-core-outbox-7");
        assertThat(sent.getValue().businessKey().value()).isEqualTo("RCV-1");
        assertThat(sent.getValue().from()).isEqualTo(ReceivableState.CREATED);
        assertThat(sent.getValue().to()).isEqualTo(ReceivableState.CONFIRMED);
        verify(outbox).markDelivered(7, 4, 42, clock.instant());
    }

    @Test
    void skipsARowAnotherWorkerClaimed() {
        when(outbox.claim(anyLong(), anyLong(), any(), any())).thenReturn(false);

        assertThat(dispatcher.dispatch(row(7, 0, 3))).isFalse();

        verifyNoInteractions(ledger);
    }

    @Test
    void ledgerUnavailableKeepsTheRowPendingWithBackoff() {
        when(outbox.claim(anyLong(), anyLong(), any(), any())).thenReturn(true);
        when(ledger.submitStateChange(any())).thenThrow(new LedgerUnavailableException("down", null));

        assertThat(dispatcher.dispatch(row(7, 2, 5))).isFalse();

        // Third attempt failed: 2s * 2^2 = 8s.
        verify(outbox).reschedule(eq(7L), eq(6L), eq(clock.instant().plusSeconds(8)), eq("LEDGER_UNAVAILABLE"),
                eq("down"), any());
        verify(outbox, never()).markFailed(anyLong(), anyLong(), anyString(), anyString(), any());
    }

    @Test
    void unexpectedErrorsAreRetriedToo() {
        when(outbox.claim(anyLong(), anyLong(), any(), any())).thenReturn(true);
        when(ledger.submitStateChange(any())).thenThrow(new IllegalStateException("bug"));

        dispatcher.dispatch(row(7, 0, 0));

        verify(outbox).reschedule(eq(7L), eq(1L), eq(clock.instant().plusSeconds(2)), anyString(), anyString(), any());
    }

    @Test
    void businessRejectionIsFinal() {
        when(outbox.claim(anyLong(), anyLong(), any(), any())).thenReturn(true);
        when(ledger.submitStateChange(any()))
                .thenThrow(new LedgerRejectedException("LEDGER.REQUEST_ID_CONFLICT", "refused"));

        assertThat(dispatcher.dispatch(row(7, 0, 0))).isFalse();

        verify(outbox).markFailed(7, 1, "LEDGER.REQUEST_ID_CONFLICT", "refused", clock.instant());
        verify(outbox, never()).reschedule(anyLong(), anyLong(), any(), any(), any(), any());
    }

    @Test
    void dispatchDueWorksThroughTheBatch() {
        when(outbox.findDue(clock.instant(), 10)).thenReturn(List.of(row(1, 0, 0), row(2, 0, 0)));
        when(outbox.claim(anyLong(), anyLong(), any(), any())).thenReturn(true);
        when(ledger.submitStateChange(any())).thenReturn(1L);

        assertThat(dispatcher.dispatchDue(10)).isEqualTo(2);

        verify(ledger, org.mockito.Mockito.times(2)).submitStateChange(any());
    }
}
