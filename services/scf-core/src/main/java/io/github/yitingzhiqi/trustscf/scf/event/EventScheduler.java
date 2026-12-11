package io.github.yitingzhiqi.trustscf.scf.event;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;

/** Background worker: scans for due event rows every {@code trustscf.scf.events.poll-interval}. */
public class EventScheduler {

    private static final Logger log = LoggerFactory.getLogger(EventScheduler.class);

    private final EventDispatcher dispatcher;
    private final int batchSize;

    public EventScheduler(EventDispatcher dispatcher, int batchSize) {
        this.dispatcher = dispatcher;
        this.batchSize = batchSize;
    }

    @Scheduled(fixedDelayString = "${trustscf.scf.events.poll-interval:1s}",
            initialDelayString = "${trustscf.scf.events.poll-interval:1s}")
    public void run() {
        try {
            int due;
            do {
                due = dispatcher.dispatchDue(batchSize);
            } while (due == batchSize);
        } catch (RuntimeException e) {
            log.error("Event dispatch run failed", e);
        }
    }
}
