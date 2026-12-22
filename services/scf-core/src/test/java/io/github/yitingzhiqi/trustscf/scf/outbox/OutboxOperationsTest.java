package io.github.yitingzhiqi.trustscf.scf.outbox;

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
import io.github.yitingzhiqi.trustscf.ledger.api.Digest;
import io.github.yitingzhiqi.trustscf.ledger.api.ReceivableState;
import io.github.yitingzhiqi.trustscf.scf.ScfErrorCode;
import io.github.yitingzhiqi.trustscf.scf.outbox.OutboxMessage.DeliveryType;
import io.github.yitingzhiqi.trustscf.scf.outbox.OutboxMessage.Status;
import io.github.yitingzhiqi.trustscf.scf.outbox.OutboxOperationLog.Action;
import io.github.yitingzhiqi.trustscf.scf.outbox.OutboxOperationLog.OperatorAction;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.transaction.support.TransactionOperations;

/** Which outbox rows an operator may replay or discard, and what gets recorded. SQL and locks: ScfCoreIT. */
class OutboxOperationsTest {

    private static final Instant NOW = Instant.parse("2026-12-22T12:00:00Z");
    private static final String MISMATCH = "LEDGER.STATE_MISMATCH";

    private final LedgerOutboxRepository outbox = mock(LedgerOutboxRepository.class);
    private final OutboxOperationLog log = mock(OutboxOperationLog.class);
    private final OutboxOperations service = new OutboxOperations(outbox, log,
            TransactionOperations.withoutTransaction(), Clock.fixed(NOW, ZoneOffset.UTC));

    private static OutboxMessage change(long id, Status status, String errorCode) {
        return new OutboxMessage(id, "KEY", DeliveryType.STATE_CHANGE, ReceivableState.CREATED,
                ReceivableState.CONFIRMED, null, status, 1, 1, Instant.EPOCH, errorCode, null, null, Instant.EPOCH);
    }

    private static OutboxMessage anchor(long id, Status status, String errorCode) {
        return new OutboxMessage(id, "KEY", DeliveryType.ANCHOR, null, null,
                Digest.sha256("event".getBytes(StandardCharsets.UTF_8)), status, 1, 1, Instant.EPOCH, errorCode, null,
                null, Instant.EPOCH);
    }

    private void stored(OutboxMessage... sameKey) {
        when(outbox.lockByBusinessKey("KEY")).thenReturn(List.of(sameKey));
        for (OutboxMessage m : sameKey) {
            when(outbox.findById(m.id())).thenReturn(Optional.of(m));
            when(outbox.replay(m.id(), NOW)).thenReturn(m.status() == Status.FAILED);
            when(outbox.discard(m.id(), NOW)).thenReturn(m.status() == Status.FAILED);
        }
    }

    private void refused(ScfErrorCode code, Runnable action) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(BusinessException.class,
                e -> assertThat(e.errorCode()).isEqualTo(code));
        verifyNoInteractions(log);
    }

    @Test
    void failedStateChangeIsQueuedAndRecordedWhenNothingOvertookIt() {
        stored(change(3, Status.DELIVERED, null), change(4, Status.FAILED, MISMATCH),
                change(5, Status.FAILED, MISMATCH), change(6, Status.DISCARDED, MISMATCH));

        service.replay(4, "ops-1");

        verify(outbox).replay(4, NOW);
        verify(log).insert(4, new OperatorAction(Action.REPLAY, "ops-1", null, Status.FAILED, MISMATCH, NOW));
    }

    @ParameterizedTest
    @EnumSource(value = Status.class, names = {"PENDING", "DELIVERED"})
    void overtakenStateChangeIsOutOfDate(Status later) {
        stored(change(4, Status.FAILED, MISMATCH), change(5, later, null));
        refused(ScfErrorCode.OUTBOX_MESSAGE_NOT_REPLAYABLE, () -> service.replay(4, "ops-1"));
    }

    @Test
    void anchorsAreIndependentOfLaterRows() {
        stored(anchor(4, Status.FAILED, "LEDGER.HASH_CONFLICT"), anchor(5, Status.DELIVERED, null));
        service.replay(4, "ops-1");
        verify(outbox).replay(4, NOW);
    }

    @Test
    void retiredFinancingStateChangesNeverReachTheLedger() {
        stored(change(4, Status.FAILED, "LEGACY_FINANCING_STATE_CHANGE"));
        refused(ScfErrorCode.OUTBOX_MESSAGE_NOT_REPLAYABLE, () -> service.replay(4, "ops-1"));
    }

    @Test
    void waitingRowIsLeftAloneSoRepeatingAReplayIsHarmless() {
        stored(change(4, Status.PENDING, null));
        assertThat(service.replay(4, "ops-1").message().status()).isEqualTo(Status.PENDING);
        verify(outbox, never()).replay(anyLong(), any());
        verify(log, never()).insert(anyLong(), any());
    }

    @ParameterizedTest
    @EnumSource(value = Status.class, names = {"DELIVERED", "DISCARDED"})
    void finishedRowsCannotBeReplayed(Status status) {
        stored(change(4, status, null));
        refused(ScfErrorCode.OUTBOX_MESSAGE_NOT_REPLAYABLE, () -> service.replay(4, "ops-1"));
    }

    @Test
    void discardKeepsTheReasonAndRepeatingItRecordsNothing() {
        stored(change(4, Status.FAILED, MISMATCH), change(5, Status.DISCARDED, MISMATCH));

        service.discard(4, "ops-1", "corrected on chain by hand");
        service.discard(5, "ops-1", "again");

        verify(log).insert(4, new OperatorAction(Action.DISCARD, "ops-1", "corrected on chain by hand", Status.FAILED,
                MISMATCH, NOW));
        verify(outbox, never()).discard(5, NOW);
    }

    @ParameterizedTest
    @EnumSource(value = Status.class, names = {"PENDING", "DELIVERED"})
    void liveRowsCannotBeDiscarded(Status status) {
        stored(change(4, status, null));
        refused(ScfErrorCode.OUTBOX_MESSAGE_NOT_DISCARDABLE, () -> service.discard(4, "ops-1", "no"));
    }

    @Test
    void unknownRowIsNotFound() {
        when(outbox.findById(9)).thenReturn(Optional.empty());
        refused(ScfErrorCode.OUTBOX_MESSAGE_NOT_FOUND, () -> service.replay(9, "ops-1"));
        refused(ScfErrorCode.OUTBOX_MESSAGE_NOT_FOUND, () -> service.discard(9, "ops-1", "x"));
    }
}
