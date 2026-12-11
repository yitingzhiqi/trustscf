package io.github.yitingzhiqi.trustscf.scf.event;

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

import io.github.yitingzhiqi.trustscf.scf.MutableClock;
import io.github.yitingzhiqi.trustscf.scf.event.EventOutboxMessage.Status;
import io.github.yitingzhiqi.trustscf.scf.outbox.OutboxBackoff;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

class EventDispatcherTest {

    private static final Duration LEASE = Duration.ofSeconds(60);

    private final EventOutboxRepository outbox = mock(EventOutboxRepository.class);
    private final EventPublisher publisher = mock(EventPublisher.class);
    private final MutableClock clock = new MutableClock();
    private final EventDispatcher dispatcher = new EventDispatcher(outbox, publisher,
            new OutboxBackoff(Duration.ofSeconds(2), Duration.ofMinutes(5)), LEASE, clock);

    private static EventOutboxMessage row(int attempts, long generation) {
        return new EventOutboxMessage(7, "EVT-7", "dev.trustscf.scf.order-events", "PO-1", "{\"eventId\":\"EVT-7\"}",
                Status.PENDING, attempts, generation, Instant.EPOCH, null, null);
    }

    @Test
    void publishesTheStoredBytesAndRecordsWhereTheyLanded() {
        Instant now = clock.instant();
        when(outbox.claim(7, 2, now, now.plus(LEASE))).thenReturn(true);
        when(publisher.publish(anyString(), anyString(), anyString(), anyString()))
                .thenReturn(new EventPublisher.Published(1, 42));
        when(outbox.markPublished(anyLong(), anyLong(), anyInt(), anyLong(), any())).thenReturn(true);

        assertThat(dispatcher.dispatch(row(0, 2))).isTrue();

        verify(publisher).publish("dev.trustscf.scf.order-events", "PO-1", "EVT-7", "{\"eventId\":\"EVT-7\"}");
        verify(outbox).markPublished(7, 3, 1, 42, now);
    }

    @Test
    void aBrokerFailureBacksOffAndKeepsTheRowPending() {
        Instant now = clock.instant();
        when(outbox.claim(anyLong(), anyLong(), any(), any())).thenReturn(true);
        when(publisher.publish(anyString(), anyString(), anyString(), anyString()))
                .thenThrow(new IllegalStateException("Kafka did not acknowledge EVT-7"));

        assertThat(dispatcher.dispatch(row(2, 5))).isFalse();

        // Third attempt: 2s doubled twice.
        verify(outbox).reschedule(7, 6, now.plusSeconds(8), "Kafka did not acknowledge EVT-7", now);
        verify(outbox, never()).markPublished(anyLong(), anyLong(), anyInt(), anyLong(), any());
    }

    @Test
    void aRowAnotherWorkerClaimedIsNotSent() {
        when(outbox.claim(anyLong(), anyLong(), any(), any())).thenReturn(false);

        assertThat(dispatcher.dispatch(row(0, 0))).isFalse();

        verifyNoInteractions(publisher);
    }

    @Test
    void losingTheLeaseAfterSendingIsOnlyLogged() {
        // The broker has the record; the next worker sends it again and consumers drop the duplicate.
        when(outbox.claim(anyLong(), anyLong(), any(), any())).thenReturn(true);
        when(publisher.publish(anyString(), anyString(), anyString(), anyString()))
                .thenReturn(new EventPublisher.Published(0, 1));
        when(outbox.markPublished(anyLong(), anyLong(), anyInt(), anyLong(), any())).thenReturn(false);

        assertThat(dispatcher.dispatch(row(0, 0))).isTrue();
        verify(outbox, never()).reschedule(anyLong(), anyLong(), any(), any(), any());
    }

    @Test
    void dispatchDueHandlesEveryDueRow() {
        when(outbox.findDue(clock.instant(), 10)).thenReturn(List.of(row(0, 0)));
        when(outbox.claim(anyLong(), anyLong(), any(), any())).thenReturn(false);

        assertThat(dispatcher.dispatchDue(10)).isEqualTo(1);
    }
}
