package io.github.yitingzhiqi.trustscf.riskagent.audit;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.github.yitingzhiqi.trustscf.riskagent.RiskAgentProperties;
import io.github.yitingzhiqi.trustscf.riskagent.audit.RunAuditStore.AnchorCandidate;
import io.github.yitingzhiqi.trustscf.riskagent.downstream.LedgerApi;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.ResourceAccessException;

class AnchorDispatcherTest {

    private static final Instant NOW = Instant.parse("2026-12-11T08:00:00Z");
    private static final String RUN_ID = "01234567-89ab-cdef-0123-456789abcdef";
    private static final String HASH = "a".repeat(64);
    private static final LedgerApi.AnchorBody BODY = new LedgerApi.AnchorBody("agent-run:" + RUN_ID, HASH);
    private final RunAuditStore store = mock(RunAuditStore.class);
    private final LedgerApi ledger = mock(LedgerApi.class);

    private AnchorDispatcher worker(int attempts) {
        var candidate = new AnchorCandidate(RUN_ID, HASH, attempts);
        when(store.dueAnchors(eq(NOW), anyInt())).thenReturn(List.of(candidate));
        when(store.claimAnchor(eq(candidate), eq(NOW), any())).thenReturn(true);
        var timeout = Duration.ofSeconds(2);
        var properties = new RiskAgentProperties(null, 8, 1024, null, null, List.of(), null, null,
                new RiskAgentProperties.Service(null, timeout, timeout), null, null, null,
                new RiskAgentProperties.Audit(Duration.ofMinutes(5), Duration.ofSeconds(5)));
        return new AnchorDispatcher(store, ledger, Clock.fixed(NOW, ZoneOffset.UTC), properties);
    }

    @Test
    void acceptsAnEmptySuccessfulResponse() {
        when(ledger.anchor(BODY)).thenReturn(ResponseEntity.accepted().build());
        worker(0).dispatchDue();
        verify(store).finishAnchor(new AnchorCandidate(RUN_ID, HASH, 0), AuditRun.AnchorStatus.SUBMITTED, null, null);
    }

    @Test
    void connectionFailureBacksOffAtFiveMinutesAtMost() {
        when(ledger.anchor(BODY)).thenThrow(new ResourceAccessException("refused"));
        worker(12).dispatchDue();
        verify(store).finishAnchor(new AnchorCandidate(RUN_ID, HASH, 12), AuditRun.AnchorStatus.PENDING,
                NOW.plusSeconds(300), "LEDGER_UNAVAILABLE");
    }
}
