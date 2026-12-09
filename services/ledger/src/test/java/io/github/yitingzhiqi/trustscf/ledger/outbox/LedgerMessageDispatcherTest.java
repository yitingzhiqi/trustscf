package io.github.yitingzhiqi.trustscf.ledger.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.github.yitingzhiqi.trustscf.ledger.MutableClock;
import io.github.yitingzhiqi.trustscf.ledger.api.AnchorReceipt;
import io.github.yitingzhiqi.trustscf.ledger.api.AnchorRequest;
import io.github.yitingzhiqi.trustscf.ledger.api.BusinessKey;
import io.github.yitingzhiqi.trustscf.ledger.api.Digest;
import io.github.yitingzhiqi.trustscf.ledger.api.HashConflictException;
import io.github.yitingzhiqi.trustscf.ledger.api.IllegalStateTransitionException;
import io.github.yitingzhiqi.trustscf.ledger.api.LedgerException;
import io.github.yitingzhiqi.trustscf.ledger.api.LedgerService;
import io.github.yitingzhiqi.trustscf.ledger.api.LedgerUnavailableException;
import io.github.yitingzhiqi.trustscf.ledger.api.ReceivableState;
import io.github.yitingzhiqi.trustscf.ledger.api.RequestId;
import io.github.yitingzhiqi.trustscf.ledger.api.RequestIdConflictException;
import io.github.yitingzhiqi.trustscf.ledger.api.StateMismatchException;
import io.github.yitingzhiqi.trustscf.ledger.api.TxReceipt;
import io.github.yitingzhiqi.trustscf.ledger.outbox.LedgerMessage.Kind;
import io.github.yitingzhiqi.trustscf.ledger.outbox.LedgerMessage.Status;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class LedgerMessageDispatcherTest {

    private static final Duration LEASE = Duration.ofSeconds(60);
    private static final Digest HASH = Digest.sha256("doc".getBytes(StandardCharsets.UTF_8));

    private final LedgerMessageRepository messages = mock(LedgerMessageRepository.class);
    private final LedgerService ledger = mock(LedgerService.class);
    private final MutableClock clock = new MutableClock();
    private final RetryPolicy policy = new RetryPolicy(3, Duration.ofSeconds(2), Duration.ofSeconds(60));
    private LedgerMessageDispatcher dispatcher;

    @BeforeEach
    void setUp() {
        dispatcher = new LedgerMessageDispatcher(messages, ledger, policy, LEASE, clock);
    }

    private static LedgerMessage anchor(long id, int attempts) {
        return new LedgerMessage(id, Kind.ANCHOR, "DOC-1", HASH.toHex(), null, null, null, Status.PENDING, attempts,
                Instant.EPOCH, null, null, null, null, null, Instant.EPOCH, Instant.EPOCH, attempts);
    }

    private static LedgerMessage stateChange(long id, int attempts) {
        return new LedgerMessage(id, Kind.STATE_CHANGE, "RCV-1", null, "req-1", ReceivableState.CREATED,
                ReceivableState.CONFIRMED, Status.PENDING, attempts, Instant.EPOCH, null, null, null, null, null,
                Instant.EPOCH, Instant.EPOCH, attempts);
    }

    private void claimable(LedgerMessage message) {
        when(messages.claim(eq(message.id()), eq(message.leaseGeneration()), any(), any())).thenReturn(true);
        when(messages.findById(message.id())).thenReturn(Optional.of(message));
    }

    @Test
    void successIsRecordedWithTheReceipt() {
        claimable(anchor(1, 0));
        when(ledger.anchorHash(new AnchorRequest(BusinessKey.of("DOC-1"), HASH)))
                .thenReturn(new AnchorReceipt(BusinessKey.of("DOC-1"), HASH, new TxReceipt("0xabc", 7, true)));

        assertThat(dispatcher.dispatch(1)).isPresent();

        verify(messages).claim(1, 0L, clock.instant(), clock.instant().plus(LEASE));
        verify(messages).markSucceeded(1, 1L, "0xabc", 7, true, clock.instant());
    }

    @Test
    void stateChangeIsSentWithItsRequestId() {
        claimable(stateChange(2, 0));
        when(ledger.recordStateChange(any())).thenReturn(new TxReceipt("0xdef", 9, false));

        dispatcher.dispatch(2);

        verify(ledger).recordStateChange(new io.github.yitingzhiqi.trustscf.ledger.api.StateChangeRequest(
                BusinessKey.of("RCV-1"), RequestId.of("req-1"), ReceivableState.CREATED, ReceivableState.CONFIRMED));
        verify(messages).markSucceeded(2, 1L, "0xdef", 9, false, clock.instant());
    }

    @Test
    void notClaimedMeansSomeoneElseHasItAndTheChainIsNotCalled() {
        when(messages.findById(1)).thenReturn(Optional.of(anchor(1, 0)));
        when(messages.claim(anyLong(), anyLong(), any(), any())).thenReturn(false);

        assertThat(dispatcher.dispatch(1)).isEmpty();

        verifyNoInteractions(ledger);
    }

    @Test
    void blockedByAnEarlierStateChangeOfTheSameKeyIsNeitherClaimedNorSent() {
        when(messages.isBlocked(3)).thenReturn(true);

        assertThat(dispatcher.dispatch(3)).isEmpty();

        verify(messages, never()).claim(anyLong(), anyLong(), any(), any());
        verifyNoInteractions(ledger);
    }

    @Test
    void claimIsFencedByTheCounterReadBeforeIt() {
        // Another worker re-claimed the row between our read (attempts=4) and our claim: we get nothing.
        when(messages.findById(1)).thenReturn(Optional.of(anchor(1, 4)));
        when(messages.claim(1, 4L, clock.instant(), clock.instant().plus(LEASE))).thenReturn(false);

        assertThat(dispatcher.dispatch(1)).isEmpty();

        verifyNoInteractions(ledger);
        verify(messages, never()).markDead(anyLong(), anyLong(), any(), any(), any());
    }

    @Test
    void fencingTokenIsTheLeaseGenerationNotTheRetryCounter() {
        // Replayed once: attempts restarted at 0, the generation kept growing (5 claims/replays so far).
        var replayed = new LedgerMessage(1, Kind.ANCHOR, "DOC-1", HASH.toHex(), null, null, null, Status.PENDING, 0,
                Instant.EPOCH, null, null, null, null, null, Instant.EPOCH, Instant.EPOCH, 5);
        claimable(replayed);
        when(ledger.anchorHash(any())).thenThrow(new LedgerUnavailableException("node down", null));

        dispatcher.dispatch(1);

        verify(messages).claim(1, 5L, clock.instant(), clock.instant().plus(LEASE));
        // Retry budget from attempts (1st attempt: 2 s backoff), token from the generation (6).
        verify(messages).scheduleRetry(1, 6L, clock.instant().plus(Duration.ofSeconds(2)), "LEDGER.CHAIN_UNAVAILABLE",
                "node down", clock.instant());
    }

    @Test
    void finishedMessageIsNotClaimed() {
        var done = new LedgerMessage(1, Kind.ANCHOR, "DOC-1", HASH.toHex(), null, null, null, Status.SUCCEEDED, 1,
                Instant.EPOCH, null, null, "0x1", 1L, true, Instant.EPOCH, Instant.EPOCH);
        when(messages.findById(1)).thenReturn(Optional.of(done));

        assertThat(dispatcher.dispatch(1)).isEmpty();

        verify(messages, never()).claim(anyLong(), anyLong(), any(), any());
    }

    @Test
    void ruleViolationsAreFinal() {
        BusinessKey key = BusinessKey.of("RCV-1");
        List<LedgerException> rejections = List.of(
                new HashConflictException(key),
                new StateMismatchException(key, ReceivableState.CREATED),
                new IllegalStateTransitionException(ReceivableState.CREATED, ReceivableState.FINANCED),
                new RequestIdConflictException(key, RequestId.of("req-1")));
        List<String> codes = List.of("LEDGER.HASH_CONFLICT", "LEDGER.STATE_MISMATCH", "LEDGER.ILLEGAL_TRANSITION",
                "LEDGER.REQUEST_ID_CONFLICT");
        for (int i = 0; i < rejections.size(); i++) {
            long id = 10 + i;
            claimable(stateChange(id, 0));
            doThrow(rejections.get(i)).when(ledger).recordStateChange(any());

            dispatcher.dispatch(id);

            verify(messages).markFailed(eq(id), eq(1L), eq(codes.get(i)), anyString(), any());
        }
        verify(messages, never()).scheduleRetry(anyLong(), anyLong(), any(), any(), any(), any());
    }

    @Test
    void outageIsRetriedWithBackoff() {
        claimable(anchor(1, 1));
        when(ledger.anchorHash(any())).thenThrow(new LedgerUnavailableException("node down", null));

        dispatcher.dispatch(1);

        verify(messages).scheduleRetry(1, 2L, clock.instant().plus(Duration.ofSeconds(4)), "LEDGER.CHAIN_UNAVAILABLE",
                "node down", clock.instant());
        verify(messages, never()).markDead(anyLong(), anyLong(), any(), any(), any());
    }

    @Test
    void lastAttemptGoesToTheDeadLetterState() {
        claimable(anchor(1, 2));
        when(ledger.anchorHash(any())).thenThrow(new LedgerUnavailableException("node down", null));

        dispatcher.dispatch(1);

        verify(messages).markDead(1, 3L, "LEDGER.CHAIN_UNAVAILABLE", "node down", clock.instant());
        verify(messages, never()).scheduleRetry(anyLong(), anyLong(), any(), any(), any(), any());
    }

    @Test
    void unexpectedErrorIsRetriedWithoutLeakingItsMessage() {
        claimable(anchor(1, 0));
        when(ledger.anchorHash(any())).thenThrow(new IllegalStateException("jdbc:mysql://secret-host/db"));

        dispatcher.dispatch(1);

        verify(messages).scheduleRetry(eq(1L), eq(1L), any(), eq("LEDGER.UNEXPECTED"),
                eq("java.lang.IllegalStateException"), any());
    }

    @Test
    void dispatchDueCountsOnlyWhatThisWorkerClaimed() {
        when(messages.findDueIds(clock.instant(), 10)).thenReturn(List.of(1L, 2L));
        claimable(anchor(1, 0));
        when(messages.findById(2)).thenReturn(Optional.of(anchor(2, 0)));
        when(messages.claim(eq(2L), anyLong(), any(), any())).thenReturn(false);
        when(ledger.anchorHash(any()))
                .thenReturn(new AnchorReceipt(BusinessKey.of("DOC-1"), HASH, new TxReceipt("0x1", 1, true)));

        assertThat(dispatcher.dispatchDue(10)).isEqualTo(1);
        verify(messages, never()).markSucceeded(eq(2L), anyLong(), anyString(), anyLong(), anyBoolean(), any());
    }
}
