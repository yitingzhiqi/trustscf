package io.github.yitingzhiqi.trustscf.knowledge.anchor;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;

/** Periodically drains the PENDING versions; see {@link AnchorDispatcher}. */
public class AnchorScheduler {

    private static final Logger log = LoggerFactory.getLogger(AnchorScheduler.class);

    private final AnchorDispatcher dispatcher;
    private final int batchSize;

    public AnchorScheduler(AnchorDispatcher dispatcher, int batchSize) {
        this.dispatcher = dispatcher;
        this.batchSize = batchSize;
    }

    @Scheduled(fixedDelayString = "${trustscf.knowledge.anchoring.poll-interval:2s}",
            initialDelayString = "${trustscf.knowledge.anchoring.poll-interval:2s}")
    public void run() {
        try {
            int due;
            // Drain a backlog without waiting a poll interval between full batches.
            do {
                due = dispatcher.dispatchDue(batchSize);
            } while (due == batchSize);
        } catch (RuntimeException e) {
            // Database hiccup: log and try again next tick; the scheduler thread must survive.
            log.error("Anchor dispatch run failed", e);
        }
    }
}
