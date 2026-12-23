package io.github.yitingzhiqi.trustscf.ledger.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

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
        var ledger = mock(LedgerMessageRepository.class);
        when(ledger.pendingBacklog()).thenReturn(new LedgerMessageRepository.PendingBacklog(2, NOW.minusSeconds(35)))
                .thenThrow(new DataAccessResourceFailureException("test failure"))
                .thenReturn(new LedgerMessageRepository.PendingBacklog(0, null));
        var metrics = new OutboxMetrics(meters, Clock.fixed(NOW, ZoneOffset.UTC), ledger, Duration.ofSeconds(15));
        metrics.refresh();
        clearInvocations(ledger);
        assertBacklog(meters, "ledger-chain", 2, 35);
        verifyNoInteractions(ledger);

        metrics.refresh();
        assertBacklog(meters, "ledger-chain", 2, 35);

        metrics.refresh();
        assertBacklog(meters, "ledger-chain", 0, 0);
        meters.close();
    }

    @Test
    void countsMessagesWaitingForAnOperatorAndRetainsTheCountAfterAFailedRefresh() {
        var meters = new SimpleMeterRegistry();
        var ledger = mock(LedgerMessageRepository.class);
        when(ledger.pendingBacklog()).thenReturn(new LedgerMessageRepository.PendingBacklog(0, null));
        when(ledger.countByStatus(LedgerMessage.Status.FAILED)).thenReturn(1L);
        when(ledger.countByStatus(LedgerMessage.Status.DEAD)).thenReturn(3L)
                .thenThrow(new DataAccessResourceFailureException("test failure")).thenReturn(0L);
        var metrics = new OutboxMetrics(meters, Clock.fixed(NOW, ZoneOffset.UTC), ledger, Duration.ofSeconds(15));

        for (int dead : new int[] {3, 3, 0}) {
            metrics.refresh();
            assertThat(meters.get("trustscf.outbox.failed").tag("outbox", "ledger-chain").tag("status", "FAILED")
                    .gauge().value()).isEqualTo(1);
            assertThat(meters.get("trustscf.outbox.failed").tag("outbox", "ledger-chain").tag("status", "DEAD")
                    .gauge().value()).isEqualTo(dead);
        }
        meters.close();
    }

    private static void assertBacklog(SimpleMeterRegistry meters, String name, int count, int age) {
        assertThat(meters.get("trustscf.outbox.pending").tag("outbox", name).gauge().value()).isEqualTo(count);
        assertThat(meters.get("trustscf.outbox.oldest.age.seconds").tag("outbox", name).gauge().value()).isEqualTo(age);
    }
}
