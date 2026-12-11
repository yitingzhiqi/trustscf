package io.github.yitingzhiqi.trustscf.scf.event;

import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;

/**
 * Background worker: scans for due event rows every {@code trustscf.scf.events.poll-interval}, on a thread of
 * its own ({@value #THREAD_NAME}). Not {@code @Scheduled}: Spring's scheduler has one thread by default, shared
 * with the ledger outbox. During a Kafka outage every send here blocks up to the send timeout, and a backlog
 * would then hold back receivable changes and financing anchors bound for a healthy ledger.
 */
public class EventScheduler implements SmartLifecycle {

    static final String THREAD_NAME = "scf-event-dispatcher";

    private static final Logger log = LoggerFactory.getLogger(EventScheduler.class);

    private final EventDispatcher dispatcher;
    private final int batchSize;
    private final Duration pollInterval;
    private ScheduledExecutorService executor;

    public EventScheduler(EventDispatcher dispatcher, int batchSize, Duration pollInterval) {
        this.dispatcher = dispatcher;
        this.batchSize = batchSize;
        this.pollInterval = pollInterval;
    }

    public void run() {
        try {
            int due;
            // Drain a backlog without waiting a poll interval between full batches.
            do {
                due = dispatcher.dispatchDue(batchSize);
            } while (due == batchSize && !Thread.currentThread().isInterrupted());
        } catch (RuntimeException e) {
            // Database hiccup: log and try again next tick; the worker thread must survive.
            log.error("Event dispatch run failed", e);
        }
    }

    @Override
    public synchronized void start() {
        if (executor != null) {
            return;
        }
        executor = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().name(THREAD_NAME).daemon()
                .factory());
        long millis = pollInterval.toMillis();
        executor.scheduleWithFixedDelay(this::run, millis, millis, TimeUnit.MILLISECONDS);
    }

    @Override
    public synchronized void stop() {
        if (executor == null) {
            return;
        }
        // An interrupted send leaves its row PENDING; the lease runs out and it is sent again.
        executor.shutdownNow();
        try {
            if (!executor.awaitTermination(5, TimeUnit.SECONDS)) {
                log.warn("Event dispatcher did not stop within 5 s");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        executor = null;
    }

    @Override
    public synchronized boolean isRunning() {
        return executor != null;
    }
}
