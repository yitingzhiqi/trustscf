package io.github.yitingzhiqi.trustscf.ledger.outbox;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Background worker: scans for due messages every {@code trustscf.ledger.dispatch.poll-interval}.
 * Safe with several instances because each message is claimed with a conditional update.
 */
public class DispatchScheduler {

    private static final Logger log = LoggerFactory.getLogger(DispatchScheduler.class);

    private final LedgerMessageDispatcher dispatcher;
    private final int batchSize;

    public DispatchScheduler(LedgerMessageDispatcher dispatcher, int batchSize) {
        this.dispatcher = dispatcher;
        this.batchSize = batchSize;
    }

    @Scheduled(fixedDelayString = "${trustscf.ledger.dispatch.poll-interval:2s}",
            initialDelayString = "${trustscf.ledger.dispatch.poll-interval:2s}")
    public void run() {
        try {
            int attempted;
            // Keep going while full batches come back, so a backlog drains without waiting a poll interval each time.
            do {
                attempted = dispatcher.dispatchDue(batchSize);
            } while (attempted == batchSize);
        } catch (RuntimeException e) {
            // Database hiccup: log and try again next tick; the scheduler must not die.
            log.error("Ledger dispatch run failed", e);
        }
    }
}
