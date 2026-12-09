package io.github.yitingzhiqi.trustscf.scf.outbox;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;

/** Background worker: scans for due outbox rows every {@code trustscf.scf.outbox.poll-interval}. */
public class OutboxScheduler {

    private static final Logger log = LoggerFactory.getLogger(OutboxScheduler.class);

    private final OutboxDispatcher dispatcher;
    private final int batchSize;

    public OutboxScheduler(OutboxDispatcher dispatcher, int batchSize) {
        this.dispatcher = dispatcher;
        this.batchSize = batchSize;
    }

    @Scheduled(fixedDelayString = "${trustscf.scf.outbox.poll-interval:1s}",
            initialDelayString = "${trustscf.scf.outbox.poll-interval:1s}")
    public void run() {
        try {
            int due;
            // Drain a backlog without waiting a poll interval between full batches.
            do {
                due = dispatcher.dispatchDue(batchSize);
            } while (due == batchSize);
        } catch (RuntimeException e) {
            // Database hiccup: log and try again next tick; the scheduler thread must survive.
            log.error("Outbox dispatch run failed", e);
        }
    }
}
