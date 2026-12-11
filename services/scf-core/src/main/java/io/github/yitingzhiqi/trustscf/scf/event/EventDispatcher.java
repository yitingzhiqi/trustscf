package io.github.yitingzhiqi.trustscf.scf.event;

import io.github.yitingzhiqi.trustscf.scf.outbox.OutboxBackoff;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Publishes due event outbox rows to Kafka, one at a time and outside any database transaction: claim
 * with a lease, send, then record PUBLISHED or back off. If the process dies after the broker took the
 * record but before PUBLISHED was written, the row is sent again: delivery is at least once, and
 * consumers deduplicate by {@code eventId} (ADR-0013 addendum). There is no FAILED state: from
 * scf-core's side every broker problem is temporary.
 */
public class EventDispatcher {

    private static final Logger log = LoggerFactory.getLogger(EventDispatcher.class);

    private final EventOutboxRepository outbox;
    private final EventPublisher publisher;
    private final OutboxBackoff backoff;
    private final Duration lease;
    private final Clock clock;

    public EventDispatcher(EventOutboxRepository outbox, EventPublisher publisher, OutboxBackoff backoff,
            Duration lease, Clock clock) {
        this.outbox = outbox;
        this.publisher = publisher;
        this.backoff = backoff;
        this.lease = lease;
        this.clock = clock;
    }

    /** Handles up to {@code limit} due rows; returns how many were due (claimed or not). */
    public int dispatchDue(int limit) {
        List<EventOutboxMessage> due = outbox.findDue(clock.instant(), limit);
        for (EventOutboxMessage message : due) {
            dispatch(message);
        }
        return due.size();
    }

    /** True when this call published the row. */
    boolean dispatch(EventOutboxMessage message) {
        Instant now = clock.instant();
        if (!outbox.claim(message.id(), message.leaseGeneration(), now, now.plus(lease))) {
            return false; // another worker got it
        }
        long generation = message.leaseGeneration() + 1;
        int attempts = message.attempts() + 1;
        try {
            EventPublisher.Published published = publisher.publish(message.topic(), message.messageKey(),
                    message.eventId(), message.payload());
            if (!outbox.markPublished(message.id(), generation, published.partition(), published.offset(),
                    clock.instant())) {
                log.warn("Event {} lost its lease before recording publication; consumers deduplicate the resend",
                        message.eventId());
            }
            log.info("Event {} published to {} partition {} offset {}", message.eventId(), message.topic(),
                    published.partition(), published.offset());
            return true;
        } catch (RuntimeException e) {
            Duration delay = backoff.after(attempts);
            outbox.reschedule(message.id(), generation, clock.instant().plus(delay), e.getMessage(), clock.instant());
            log.warn("Event {} not published (attempt {}), retry in {}: {}", message.eventId(), attempts, delay,
                    e.getMessage());
            return false;
        }
    }
}
