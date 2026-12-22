package io.github.yitingzhiqi.trustscf.riskagent.audit;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

/**
 * Runs the sweep on its own thread, so a long one never delays anchoring. Every instance sweeps by itself: a
 * shared "last run" row would let whoever can edit the database switch the check off.
 */
@Component
class AuditSweepScheduler implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(AuditSweepScheduler.class);

    private final AuditSweep sweep;
    private final AuditSweepProperties properties;
    private ScheduledExecutorService executor;

    AuditSweepScheduler(AuditSweep sweep, AuditSweepProperties properties) {
        this.sweep = sweep;
        this.properties = properties;
    }

    private void tick() {
        try {
            sweep.sweep();
        } catch (RuntimeException e) {
            log.error("Agent audit sweep failed", e);
        }
    }

    @Override
    public synchronized void start() {
        if (executor == null) {
            executor = Executors.newSingleThreadScheduledExecutor(
                    Thread.ofPlatform().name("risk-agent-audit-sweep").daemon().factory());
            executor.scheduleWithFixedDelay(this::tick, properties.initialDelay().toMillis(),
                    properties.interval().toMillis(), TimeUnit.MILLISECONDS);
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
                log.warn("Agent audit sweep did not stop within 5 s");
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
