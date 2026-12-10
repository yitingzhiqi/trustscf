package io.github.yitingzhiqi.trustscf.knowledge.index;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;

/** Periodically indexes the PENDING versions; see {@link IndexDispatcher}. */
public class IndexScheduler {

    private static final Logger log = LoggerFactory.getLogger(IndexScheduler.class);

    private final IndexDispatcher dispatcher;
    private final int batchSize;

    public IndexScheduler(IndexDispatcher dispatcher, int batchSize) {
        this.dispatcher = dispatcher;
        this.batchSize = batchSize;
    }

    @Scheduled(fixedDelayString = "${trustscf.knowledge.index.dispatch.poll-interval:2s}",
            initialDelayString = "${trustscf.knowledge.index.dispatch.poll-interval:2s}")
    public void run() {
        try {
            int due;
            do {
                due = dispatcher.indexDue(batchSize);
            } while (due == batchSize);
        } catch (RuntimeException e) {
            // Database hiccup: log and try again next tick; the scheduler thread must survive.
            log.error("Index run failed", e);
        }
    }
}
