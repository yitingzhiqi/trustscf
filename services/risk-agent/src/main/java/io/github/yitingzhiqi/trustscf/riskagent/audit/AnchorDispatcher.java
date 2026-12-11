package io.github.yitingzhiqi.trustscf.riskagent.audit;

import io.github.yitingzhiqi.trustscf.riskagent.RiskAgentProperties;
import io.github.yitingzhiqi.trustscf.riskagent.audit.AuditRun.AnchorStatus;
import io.github.yitingzhiqi.trustscf.riskagent.audit.RunAuditStore.AnchorCandidate;
import io.github.yitingzhiqi.trustscf.riskagent.downstream.LedgerApi;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

/** The completed run is its own outbox. No database transaction is held across a ledger request. */
@Component
class AnchorDispatcher implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(AnchorDispatcher.class);
    private static final int BATCH_SIZE = 32;
    private static final long INITIAL_BACKOFF_SECONDS = 5;
    private static final long MAX_BACKOFF_SECONDS = 300;

    private final RunAuditStore store;
    private final LedgerApi ledger;
    private final Clock clock;
    private final Duration interval;
    private final Duration lease;
    private ScheduledExecutorService executor;

    AnchorDispatcher(RunAuditStore store, LedgerApi ledger, Clock clock, RiskAgentProperties properties) {
        this.store = store;
        this.ledger = ledger;
        this.clock = clock;
        this.interval = properties.audit().anchorInterval();
        // Leave time to persist the outcome after the configured HTTP deadlines.
        this.lease = properties.ledger().connectTimeout().plus(properties.ledger().readTimeout()).plusSeconds(30);
    }

    void dispatchDue() {
        for (AnchorCandidate candidate : store.dueAnchors(clock.instant(), BATCH_SIZE)) {
            if (Thread.currentThread().isInterrupted()) {
                return;
            }
            Instant now = clock.instant();
            if (store.claimAnchor(candidate, now, now.plus(lease))) {
                dispatch(candidate);
            }
        }
    }

    private void dispatch(AnchorCandidate candidate) {
        int code;
        try {
            code = ledger.anchor(new LedgerApi.AnchorBody(RunVerification.businessKey(candidate.runId()),
                    candidate.summarySha256())).getStatusCode().value();
        } catch (RestClientResponseException e) {
            code = e.getStatusCode().value();
        } catch (RestClientException e) {
            retry(candidate, "LEDGER_UNAVAILABLE");
            return;
        }
        if (code >= 200 && code < 300) {
            record(candidate, AnchorStatus.SUBMITTED, null, null);
        } else if (code >= 400 && code < 500) {
            record(candidate, AnchorStatus.REJECTED, null, "HTTP_" + code);
        } else {
            retry(candidate, "HTTP_" + code);
        }
    }

    private void retry(AnchorCandidate candidate, String error) {
        long seconds = Math.min(MAX_BACKOFF_SECONDS, INITIAL_BACKOFF_SECONDS << Math.min(candidate.attempts(), 6));
        record(candidate, AnchorStatus.PENDING, clock.instant().plusSeconds(seconds), error);
    }

    private void record(AnchorCandidate candidate, AnchorStatus status, Instant nextAt, String error) {
        if (store.finishAnchor(candidate, status, nextAt, error)) {
            log.info("risk agent anchor runId={} summarySha256={} anchorStatus={} attempt={} nextAt={} error={}",
                    candidate.runId(), candidate.summarySha256(), status, candidate.attempts() + 1, nextAt, error);
        }
    }

    private void tick() {
        try {
            dispatchDue();
        } catch (RuntimeException e) {
            log.error("Risk agent anchor poll failed", e);
        }
    }

    @Override
    public synchronized void start() {
        if (executor == null) {
            executor = Executors.newSingleThreadScheduledExecutor(
                    Thread.ofPlatform().name("risk-agent-anchor-dispatcher").daemon().factory());
            long millis = interval.toMillis();
            executor.scheduleWithFixedDelay(this::tick, millis, millis, TimeUnit.MILLISECONDS);
        }
    }

    @Override
    public synchronized void stop() {
        if (executor == null) {
            return;
        }
        executor.shutdownNow();
        try {
            if (!executor.awaitTermination(5, TimeUnit.SECONDS)) {
                log.warn("Risk agent anchor dispatcher did not stop within 5 s");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            executor = null;
        }
    }

    @Override
    public synchronized boolean isRunning() {
        return executor != null;
    }
}
