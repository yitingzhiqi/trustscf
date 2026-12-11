package io.github.yitingzhiqi.trustscf.scf.event;

import java.time.Instant;

/** Row of {@code event_outbox}: one business event waiting for (or already on) Kafka. */
public record EventOutboxMessage(
        long id,
        String eventId,
        String topic,
        String messageKey,
        String payload,
        Status status,
        int attempts,
        long leaseGeneration,
        Instant nextAttemptAt,
        Integer kafkaPartition,
        Long kafkaOffset) {

    public enum Status {
        /** Waiting for publication, or in flight under a lease. */
        PENDING,
        /** The broker acknowledged the record (acks=all). */
        PUBLISHED
    }
}
