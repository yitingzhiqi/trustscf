package io.github.yitingzhiqi.trustscf.scf.receivable;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.github.yitingzhiqi.trustscf.common.core.error.BusinessException;
import io.github.yitingzhiqi.trustscf.ledger.api.ReceivableState;
import io.github.yitingzhiqi.trustscf.scf.CommandsRunInline;
import io.github.yitingzhiqi.trustscf.scf.MutableClock;
import io.github.yitingzhiqi.trustscf.scf.ScfErrorCode;
import io.github.yitingzhiqi.trustscf.scf.event.BusinessEvents;
import io.github.yitingzhiqi.trustscf.scf.outbox.LedgerOutboxRepository;
import java.math.BigDecimal;
import org.junit.jupiter.api.Test;

class ReceivableServiceTest {

    private final ReceivableMapper mapper = mock(ReceivableMapper.class);
    private final LedgerOutboxRepository outbox = mock(LedgerOutboxRepository.class);
    private final MutableClock clock = new MutableClock();
    private final BusinessEvents events = mock(BusinessEvents.class);
    private final ReceivableService service = new ReceivableService(mapper, outbox, CommandsRunInline.create(),
            events, clock);

    private Receivable stored(ReceivableStatus status) {
        var r = new Receivable();
        r.setId(9L);
        r.setReceivableNo("RCV-9");
        r.setAmount(new BigDecimal("100.00"));
        r.setStatus(status);
        r.setVersion(3);
        when(mapper.selectById(9L)).thenReturn(r);
        return r;
    }

    @Test
    void confirmUpdatesUnderTheLockAndWritesTheOutboxRow() {
        stored(ReceivableStatus.CREATED);
        when(mapper.updateById(any(Receivable.class))).thenReturn(1);

        service.confirm("req-1", 9);

        verify(mapper).updateById(org.mockito.ArgumentMatchers.<Receivable>argThat(
                r -> r.getStatus() == ReceivableStatus.CONFIRMED && r.getVersion() == 3));
        verify(outbox).insert("RCV-9", ReceivableState.CREATED, ReceivableState.CONFIRMED, clock.instant());
        verify(events).receivableChanged(org.mockito.ArgumentMatchers.<Receivable>argThat(
                r -> r.getStatus() == ReceivableStatus.CONFIRMED), org.mockito.ArgumentMatchers.eq(
                        ReceivableStatus.CREATED), org.mockito.ArgumentMatchers.eq(clock.instant()));
    }

    @Test
    void cancelFromConfirmed() {
        stored(ReceivableStatus.CONFIRMED);
        when(mapper.updateById(any(Receivable.class))).thenReturn(1);

        service.cancel("req-1", 9);

        verify(outbox).insert("RCV-9", ReceivableState.CONFIRMED, ReceivableState.CANCELLED, clock.instant());
    }

    @Test
    void illegalTransitionChangesNothing() {
        stored(ReceivableStatus.CONFIRMED);

        assertThatThrownBy(() -> service.confirm("req-1", 9))
                .extracting(e -> ((BusinessException) e).errorCode()).isEqualTo(ScfErrorCode.ILLEGAL_TRANSITION);
        verify(mapper, never()).updateById(any(Receivable.class));
        verify(outbox, never()).insert(anyString(), any(), any(), any());
        verify(events, never()).receivableChanged(any(), any(), any());
    }

    @Test
    void lostOptimisticLockIsAConcurrentUpdateAndWritesNoOutboxRow() {
        stored(ReceivableStatus.CREATED);
        when(mapper.updateById(any(Receivable.class))).thenReturn(0);

        assertThatThrownBy(() -> service.confirm("req-1", 9))
                .extracting(e -> ((BusinessException) e).errorCode()).isEqualTo(ScfErrorCode.CONCURRENT_UPDATE);
        verify(outbox, never()).insert(anyString(), any(), any(), any());
        verify(events, never()).receivableChanged(any(), any(), any());
    }

    @Test
    void unknownReceivable() {
        assertThatThrownBy(() -> service.confirm("req-1", 404))
                .extracting(e -> ((BusinessException) e).errorCode()).isEqualTo(ScfErrorCode.RECEIVABLE_NOT_FOUND);
    }

    @Test
    void createStartsAtCreatedAndQueuesTheFirstLedgerTransition() {
        var r = new Receivable();
        r.setId(5L);

        service.create(r);

        assertThat(r.getReceivableNo()).isEqualTo("RCV-5");
        assertThat(r.getStatus()).isEqualTo(ReceivableStatus.CREATED);
        assertThat(r.getVersion()).isZero();
        verify(mapper).insert(r);
        verify(outbox).insert("RCV-5", ReceivableState.NONE, ReceivableState.CREATED, clock.instant());
        verify(events).receivableChanged(r, null, clock.instant());
    }
}
