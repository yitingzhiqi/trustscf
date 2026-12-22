package io.github.yitingzhiqi.trustscf.scf.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.github.yitingzhiqi.trustscf.scf.event.EventOutboxRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;

class OutboxMetricsTest {

    private static final Instant NOW = Instant.parse("2026-01-01T12:00:00Z");

    @Test
    void readsCachedGaugeValuesAndRetainsThemAfterFailedRefresh() {
        var meters = new SimpleMeterRegistry();
        var ledger = mock(LedgerOutboxRepository.class);
        when(ledger.pendingBacklog()).thenReturn(new LedgerOutboxRepository.PendingBacklog(2, NOW.minusSeconds(35)))
                .thenThrow(new DataAccessResourceFailureException("test failure"))
                .thenReturn(new LedgerOutboxRepository.PendingBacklog(0, null));
        var event = mock(EventOutboxRepository.class);
        when(event.pendingBacklog()).thenReturn(new EventOutboxRepository.PendingBacklog(2, NOW.minusSeconds(35)))
                .thenThrow(new DataAccessResourceFailureException("test failure"))
                .thenReturn(new EventOutboxRepository.PendingBacklog(0, null));
        var metrics = new OutboxMetrics(meters, Clock.fixed(NOW, ZoneOffset.UTC), ledger, event, Duration.ofSeconds(15));
        metrics.refresh();
        clearInvocations(ledger, event);
        assertBacklog(meters, "scf-ledger", 2, 35);
        assertBacklog(meters, "scf-event", 2, 35);
        verifyNoInteractions(ledger, event);

        metrics.refresh();
        assertBacklog(meters, "scf-ledger", 2, 35);
        assertBacklog(meters, "scf-event", 2, 35);

        metrics.refresh();
        assertBacklog(meters, "scf-ledger", 0, 0);
        assertBacklog(meters, "scf-event", 0, 0);
        meters.close();
    }

    @Test
    void countsRowsWaitingForAnOperatorAndRetainsTheCountAfterAFailedRefresh() {
        var meters = new SimpleMeterRegistry();
        var ledger = mock(LedgerOutboxRepository.class);
        when(ledger.countByStatus(OutboxMessage.Status.FAILED)).thenReturn(3L)
                .thenThrow(new DataAccessResourceFailureException("test failure")).thenReturn(0L);
        when(ledger.pendingBacklog()).thenReturn(new LedgerOutboxRepository.PendingBacklog(0, null));
        var event = mock(EventOutboxRepository.class);
        when(event.pendingBacklog()).thenReturn(new EventOutboxRepository.PendingBacklog(0, null));
        var metrics = new OutboxMetrics(meters, Clock.fixed(NOW, ZoneOffset.UTC), ledger, event, Duration.ofSeconds(15));

        for (int failed : new int[] {3, 3, 0}) {
            metrics.refresh();
            assertThat(meters.get("trustscf.outbox.failed").tag("outbox", "scf-ledger").tag("status", "FAILED")
                    .gauge().value()).isEqualTo(failed);
        }
        meters.close();
    }

    private static void assertBacklog(SimpleMeterRegistry meters, String name, int count, int age) {
        assertThat(meters.get("trustscf.outbox.pending").tag("outbox", name).gauge().value()).isEqualTo(count);
        assertThat(meters.get("trustscf.outbox.oldest.age.seconds").tag("outbox", name).gauge().value()).isEqualTo(age);
    }
}
