package io.github.yitingzhiqi.trustscf.ledger.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.github.yitingzhiqi.trustscf.common.core.error.BusinessException;
import io.github.yitingzhiqi.trustscf.ledger.LedgerErrorCode;
import io.github.yitingzhiqi.trustscf.ledger.api.ReceivableState;
import io.github.yitingzhiqi.trustscf.ledger.outbox.LedgerMessage.Kind;
import io.github.yitingzhiqi.trustscf.ledger.outbox.LedgerMessage.Status;
import io.github.yitingzhiqi.trustscf.ledger.outbox.MessageOperationLog.Action;
import io.github.yitingzhiqi.trustscf.ledger.outbox.MessageOperationLog.OperatorAction;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.transaction.support.TransactionOperations;

/** Which messages an operator may replay or discard, and what gets recorded. SQL and locks: LedgerServiceIT. */
class LedgerMessageOperationsTest {

    private static final Instant NOW = Instant.parse("2026-12-22T12:00:00Z");
    private static final String MISMATCH = "LEDGER.STATE_MISMATCH";
    private static final String OUTAGE = "LEDGER.CHAIN_UNAVAILABLE";

    private final LedgerMessageRepository messages = mock(LedgerMessageRepository.class);
    private final MessageOperationLog log = mock(MessageOperationLog.class);
    private final LedgerMessageDispatcher dispatcher = mock(LedgerMessageDispatcher.class);
    private final LedgerMessageOperations service = operations(true);

    private LedgerMessageOperations operations(boolean dispatchOnReplay) {
        return new LedgerMessageOperations(messages, log, dispatcher, TransactionOperations.withoutTransaction(),
                Clock.fixed(NOW, ZoneOffset.UTC), dispatchOnReplay);
    }

    private static LedgerMessage change(long id, Status status, String errorCode) {
        return new LedgerMessage(id, Kind.STATE_CHANGE, "RCV-1", null, "req-" + id, ReceivableState.CREATED,
                ReceivableState.CONFIRMED, status, 1, Instant.EPOCH, errorCode, null, null, null, null, Instant.EPOCH,
                Instant.EPOCH);
    }

    /** Stores the state changes of one key; the locked read and the plain read agree. */
    private void stored(LedgerMessage... sameKey) {
        when(messages.lockByBusinessKey("RCV-1", Kind.STATE_CHANGE)).thenReturn(List.of(sameKey));
        for (LedgerMessage m : sameKey) {
            when(messages.findById(m.id())).thenReturn(Optional.of(m));
            boolean stuck = m.status() == Status.DEAD || m.status() == Status.FAILED;
            when(messages.replay(m.id(), NOW)).thenReturn(stuck);
            when(messages.discard(m.id(), NOW)).thenReturn(stuck);
        }
    }

    private void refused(LedgerErrorCode code, Runnable action) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(BusinessException.class,
                e -> assertThat(e.errorCode()).isEqualTo(code));
        verifyNoInteractions(log, dispatcher);
    }

    @Test
    void deadMessageIsQueuedRecordedAndTriedAtOnce() {
        stored(change(4, Status.DEAD, OUTAGE), change(5, Status.PENDING, null));

        service.replay(4, "ops-1");

        verify(messages).replay(4, NOW);
        verify(log).insert(4, new OperatorAction(Action.REPLAY, "ops-1", null, Status.DEAD, OUTAGE, NOW));
        verify(dispatcher).dispatch(4);
    }

    @Test
    void withoutDispatchOnAcceptTheReplayedMessageWaitsForTheWorker() {
        stored(change(4, Status.DEAD, OUTAGE));

        operations(false).replay(4, "ops-1");

        verify(messages).replay(4, NOW);
        verifyNoInteractions(dispatcher);
    }

    @Test
    void waitingMessageIsLeftAloneSoRepeatingAReplayIsHarmless() {
        stored(change(4, Status.PENDING, null));

        assertThat(service.replay(4, "ops-1").message().status()).isEqualTo(Status.PENDING);

        verify(messages, never()).replay(anyLong(), any());
        verify(log, never()).insert(anyLong(), any());
        verifyNoInteractions(dispatcher);
    }

    @ParameterizedTest
    @EnumSource(value = Status.class, names = {"SUCCEEDED", "DISCARDED"})
    void finishedMessagesCannotBeReplayed(Status status) {
        stored(change(4, status, null));
        refused(LedgerErrorCode.MESSAGE_NOT_REPLAYABLE, () -> service.replay(4, "ops-1"));
    }

    @Test
    void stateMismatchCanBeReplayedWhenOnlyFailedOrDiscardedChangesFollow() {
        stored(change(3, Status.SUCCEEDED, null), change(4, Status.FAILED, MISMATCH),
                change(5, Status.FAILED, MISMATCH), change(6, Status.DISCARDED, MISMATCH));

        service.replay(4, "ops-1");

        verify(log).insert(4, new OperatorAction(Action.REPLAY, "ops-1", null, Status.FAILED, MISMATCH, NOW));
        verify(dispatcher).dispatch(4);
    }

    @ParameterizedTest
    @EnumSource(value = Status.class, names = {"PENDING", "DEAD", "SUCCEEDED"})
    void overtakenStateChangeIsOutOfDate(Status later) {
        stored(change(4, Status.FAILED, MISMATCH), change(5, later, null));
        refused(LedgerErrorCode.MESSAGE_NOT_REPLAYABLE, () -> service.replay(4, "ops-1"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"LEDGER.HASH_CONFLICT", "LEDGER.ILLEGAL_TRANSITION", "LEDGER.REQUEST_ID_CONFLICT"})
    void rejectionsThatCanNeverChangeAreNotReplayed(String errorCode) {
        stored(change(4, Status.FAILED, errorCode));
        refused(LedgerErrorCode.MESSAGE_NOT_REPLAYABLE, () -> service.replay(4, "ops-1"));
    }

    @ParameterizedTest
    @EnumSource(value = Status.class, names = {"FAILED", "DEAD"})
    void discardKeepsTheReasonAndSendsNothing(Status status) {
        stored(change(4, status, MISMATCH));

        service.discard(4, "ops-1", "entered twice");

        verify(messages).discard(4, NOW);
        verify(log).insert(4, new OperatorAction(Action.DISCARD, "ops-1", "entered twice", status, MISMATCH, NOW));
        verifyNoInteractions(dispatcher);
    }

    @Test
    void discardingTwiceRecordsOnce() {
        stored(change(4, Status.DISCARDED, MISMATCH));
        service.discard(4, "ops-1", "again");
        verify(messages, never()).discard(anyLong(), any());
        verify(log, never()).insert(anyLong(), any());
    }

    @ParameterizedTest
    @EnumSource(value = Status.class, names = {"PENDING", "SUCCEEDED"})
    void liveMessagesCannotBeDiscarded(Status status) {
        stored(change(4, status, null));
        refused(LedgerErrorCode.MESSAGE_NOT_DISCARDABLE, () -> service.discard(4, "ops-1", "no"));
    }

    @Test
    void unknownMessageIsNotFound() {
        when(messages.findById(9)).thenReturn(Optional.empty());
        refused(LedgerErrorCode.MESSAGE_NOT_FOUND, () -> service.replay(9, "ops-1"));
        refused(LedgerErrorCode.MESSAGE_NOT_FOUND, () -> service.discard(9, "ops-1", "x"));
    }
}
