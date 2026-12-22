package io.github.yitingzhiqi.trustscf.scf.outbox;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Delivers due outbox rows to the ledger, one row at a time and outside any database transaction:
 *
 * <ol>
 *   <li>claim the row with a lease (conditional UPDATE, safe with several instances);</li>
 *   <li>call the ledger;</li>
 *   <li>record the outcome, fenced by the claimed lease generation: DELIVERED, FAILED (business
 *       rejection, final) or PENDING again with exponential backoff (ledger unavailable).</li>
 * </ol>
 *
 * If the process dies anywhere in between, the row is still PENDING: either never claimed, or its
 * lease runs out. The next run sends it again with its original deduplication key. The ledger and
 * the contract apply each state change or anchor at most once.
 */
public class OutboxDispatcher {

    private static final Logger log = LoggerFactory.getLogger(OutboxDispatcher.class);

    private final LedgerOutboxRepository outbox;
    private final LedgerClient ledger;
    private final OutboxBackoff backoff;
    private final Duration lease;
    private final Clock clock;

    public OutboxDispatcher(LedgerOutboxRepository outbox, LedgerClient ledger, OutboxBackoff backoff, Duration lease,
            Clock clock) {
        this.outbox = outbox;
        this.ledger = ledger;
        this.backoff = backoff;
        this.lease = lease;
        this.clock = clock;
    }

    /** Handles up to {@code limit} due rows; returns how many were due (claimed or not). */
    public int dispatchDue(int limit) {
        List<OutboxMessage> due = outbox.findDue(clock.instant(), limit);
        for (OutboxMessage message : due) {
            dispatch(message);
        }
        return due.size();
    }

    /** True when this call delivered the row. */
    boolean dispatch(OutboxMessage message) {
        Instant now = clock.instant();
        if (!outbox.claim(message.id(), message.leaseGeneration(), now, now.plus(lease))) {
            return false; // another worker got it
        }
        long generation = message.leaseGeneration() + 1;
        int attempts = message.attempts() + 1;
        try {
            long ledgerMessageId = switch (message.deliveryType()) {
                case STATE_CHANGE -> ledger.submitStateChange(message.toRequest());
                case ANCHOR -> ledger.submitAnchor(message.toAnchorRequest());
            };
            if (!outbox.markDelivered(message.id(), generation, ledgerMessageId, clock.instant())) {
                log.warn("Outbox row {} lost its lease before recording delivery; the ledger deduplicates the resend",
                        message.id());
            }
            log.info("Outbox row {} ({} {}) delivered to ledger as message {}", message.id(),
                    message.deliveryType(), message.businessKey(), ledgerMessageId);
            return true;
        } catch (LedgerRejectedException e) {
            outbox.markFailed(message.id(), generation, e.errorCode(), e.getMessage(), clock.instant());
            // Needs an operator (/api/scf/ops/outbox): scf-core and the chain disagree. Never retried on its own.
            log.error("Outbox row {} ({} {}) rejected by ledger: {}", message.id(), message.deliveryType(),
                    message.businessKey(), e.errorCode());
            return false;
        } catch (RuntimeException e) {
            // LedgerUnavailableException, or anything unexpected: keep the row and try again later.
            Duration delay = backoff.after(attempts);
            outbox.reschedule(message.id(), generation, clock.instant().plus(delay), "LEDGER_UNAVAILABLE",
                    e.getMessage(), clock.instant());
            log.warn("Outbox row {} not delivered (attempt {}), retry in {}: {}", message.id(), attempts, delay,
                    e.getMessage());
            return false;
        }
    }
}
