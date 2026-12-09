package io.github.yitingzhiqi.trustscf.ledger.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.github.yitingzhiqi.trustscf.common.core.error.BusinessException;
import io.github.yitingzhiqi.trustscf.ledger.LedgerErrorCode;
import io.github.yitingzhiqi.trustscf.ledger.MutableClock;
import io.github.yitingzhiqi.trustscf.ledger.api.AnchorRequest;
import io.github.yitingzhiqi.trustscf.ledger.api.BusinessKey;
import io.github.yitingzhiqi.trustscf.ledger.api.Digest;
import io.github.yitingzhiqi.trustscf.ledger.api.ReceivableState;
import io.github.yitingzhiqi.trustscf.ledger.api.RequestId;
import io.github.yitingzhiqi.trustscf.ledger.api.StateChangeRequest;
import io.github.yitingzhiqi.trustscf.ledger.outbox.LedgerMessage.Kind;
import io.github.yitingzhiqi.trustscf.ledger.outbox.LedgerMessage.Status;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

class LedgerCommandServiceTest {

    private static final Digest HASH = Digest.sha256("doc".getBytes(StandardCharsets.UTF_8));
    private static final AnchorRequest ANCHOR = new AnchorRequest(BusinessKey.of("DOC-1"), HASH);
    private static final StateChangeRequest CREATE = new StateChangeRequest(BusinessKey.of("RCV-1"),
            RequestId.of("req-1"), ReceivableState.NONE, ReceivableState.CREATED);

    private final LedgerMessageRepository messages = mock(LedgerMessageRepository.class);
    private final LedgerMessageDispatcher dispatcher = mock(LedgerMessageDispatcher.class);
    private final TransactionTemplate transactions = mock(TransactionTemplate.class);
    private final MutableClock clock = new MutableClock();
    private LedgerCommandService service;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        when(transactions.execute(any())).thenAnswer(
                inv -> ((TransactionCallback<Object>) inv.getArgument(0)).doInTransaction(new SimpleTransactionStatus()));
        service = new LedgerCommandService(messages, dispatcher, transactions, clock, true);
    }

    private static LedgerMessage message(long id, Kind kind, Status status, String errorCode) {
        boolean anchor = kind == Kind.ANCHOR;
        return new LedgerMessage(id, kind, anchor ? "DOC-1" : "RCV-1", anchor ? HASH.toHex() : null,
                anchor ? null : "req-1", anchor ? null : ReceivableState.NONE,
                anchor ? null : ReceivableState.CREATED, status, 1, Instant.EPOCH, errorCode, null, null, null, null,
                Instant.EPOCH, Instant.EPOCH);
    }

    @Test
    void newAnchorIsStoredThenSentAtOnce() {
        var sent = message(5, Kind.ANCHOR, Status.SUCCEEDED, null);
        when(messages.findByDedupKey(LedgerMessage.dedupKey(ANCHOR))).thenReturn(Optional.empty());
        when(messages.findLiveAnchorWithOtherHash(ANCHOR)).thenReturn(Optional.empty());
        when(messages.insertAnchor(ANCHOR, clock.instant())).thenReturn(5L);
        when(dispatcher.dispatch(5)).thenReturn(Optional.of(sent));

        var accepted = service.anchor(ANCHOR);

        assertThat(accepted.duplicate()).isFalse();
        assertThat(accepted.message()).isEqualTo(sent);
    }

    @Test
    void withoutDispatchOnAcceptTheMessageWaitsForTheWorker() {
        service = new LedgerCommandService(messages, dispatcher, transactions, clock, false);
        var pending = message(5, Kind.ANCHOR, Status.PENDING, null);
        when(messages.findByDedupKey(any())).thenReturn(Optional.empty());
        when(messages.findLiveAnchorWithOtherHash(ANCHOR)).thenReturn(Optional.empty());
        when(messages.insertAnchor(ANCHOR, clock.instant())).thenReturn(5L);
        when(messages.findById(5)).thenReturn(Optional.of(pending));

        assertThat(service.anchor(ANCHOR).message().status()).isEqualTo(Status.PENDING);
        verify(dispatcher, never()).dispatch(anyLong());
    }

    @Test
    void duplicateIsAnsweredFromTheTableWithoutInsertOrSend() {
        var stored = message(5, Kind.ANCHOR, Status.SUCCEEDED, null);
        when(messages.findByDedupKey(LedgerMessage.dedupKey(ANCHOR))).thenReturn(Optional.of(stored));

        var accepted = service.anchor(ANCHOR);

        assertThat(accepted.duplicate()).isTrue();
        verify(messages, never()).insertAnchor(any(), any());
        verify(dispatcher, never()).dispatch(anyLong());
    }

    @Test
    void lostInsertRaceIsADuplicate() {
        var stored = message(5, Kind.STATE_CHANGE, Status.PENDING, null);
        when(messages.findByDedupKey(LedgerMessage.dedupKey(CREATE)))
                .thenReturn(Optional.empty())
                .thenReturn(Optional.of(stored));
        when(messages.insertStateChange(CREATE, clock.instant())).thenThrow(new DuplicateKeyException("uk"));

        var accepted = service.recordStateChange(CREATE);

        assertThat(accepted.duplicate()).isTrue();
        assertThat(accepted.message()).isEqualTo(stored);
        verify(dispatcher, never()).dispatch(anyLong());
    }

    @Test
    void reusedRequestIdForAnotherTransitionIsRefused() {
        when(messages.findByDedupKey(any())).thenReturn(Optional.of(message(5, Kind.STATE_CHANGE, Status.SUCCEEDED,
                null)));
        var other = new StateChangeRequest(BusinessKey.of("RCV-1"), RequestId.of("req-1"), ReceivableState.CREATED,
                ReceivableState.CONFIRMED);

        assertThatThrownBy(() -> service.recordStateChange(other))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.errorCode()).isEqualTo(LedgerErrorCode.REQUEST_ID_CONFLICT));
    }

    @Test
    void illegalTransitionNeverTouchesTheTable() {
        var illegal = new StateChangeRequest(BusinessKey.of("RCV-1"), RequestId.of("req-1"), ReceivableState.NONE,
                ReceivableState.SETTLED);

        assertThatThrownBy(() -> service.recordStateChange(illegal))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.errorCode()).isEqualTo(LedgerErrorCode.ILLEGAL_TRANSITION));
        verify(messages, never()).findByDedupKey(any());
    }

    @Test
    void anchorWithAnotherHashUnderTheSameKeyIsRefusedBeforeInsert() {
        when(messages.findByDedupKey(any())).thenReturn(Optional.empty());
        when(messages.findLiveAnchorWithOtherHash(ANCHOR))
                .thenReturn(Optional.of(message(3, Kind.ANCHOR, Status.PENDING, null)));

        assertThatThrownBy(() -> service.anchor(ANCHOR))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.errorCode()).isEqualTo(LedgerErrorCode.HASH_CONFLICT));
        verify(messages, never()).insertAnchor(any(), any());
    }

    @Test
    void failedMessageAnswersWithItsErrorCodeEveryTime() {
        when(messages.findByDedupKey(any())).thenReturn(Optional.of(
                message(5, Kind.STATE_CHANGE, Status.FAILED, "LEDGER.STATE_MISMATCH")));

        for (int i = 0; i < 2; i++) {
            assertThatThrownBy(() -> service.recordStateChange(CREATE))
                    .isInstanceOfSatisfying(BusinessException.class,
                            e -> assertThat(e.errorCode()).isEqualTo(LedgerErrorCode.STATE_MISMATCH));
        }
    }

    @Test
    void replayOnlyFromDead() {
        when(messages.findById(1)).thenReturn(Optional.of(message(1, Kind.ANCHOR, Status.SUCCEEDED, null)));
        when(messages.replay(1, clock.instant())).thenReturn(false);
        assertThatThrownBy(() -> service.replay(1))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.errorCode()).isEqualTo(LedgerErrorCode.MESSAGE_NOT_REPLAYABLE));

        var pending = message(2, Kind.ANCHOR, Status.PENDING, null);
        when(messages.findById(2)).thenReturn(Optional.of(pending));
        assertThat(service.replay(2)).as("already queued: idempotent").isEqualTo(pending);
        verify(messages, never()).replay(2, clock.instant());

        when(messages.findById(3)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.replay(3))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.errorCode()).isEqualTo(LedgerErrorCode.MESSAGE_NOT_FOUND));
    }

    @Test
    void replayOfDeadMessageSendsItAgain() {
        var dead = message(4, Kind.ANCHOR, Status.DEAD, "LEDGER.CHAIN_UNAVAILABLE");
        var sent = message(4, Kind.ANCHOR, Status.SUCCEEDED, null);
        when(messages.findById(4)).thenReturn(Optional.of(dead));
        when(messages.replay(4, clock.instant())).thenReturn(true);
        when(dispatcher.dispatch(4)).thenReturn(Optional.of(sent));

        assertThat(service.replay(4)).isEqualTo(sent);
    }
}
