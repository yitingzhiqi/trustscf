package io.github.yitingzhiqi.trustscf.scf.event;

/** Sends one event record to the broker and waits for the acknowledgement. */
public interface EventPublisher {

    /** Where the broker stored the record. */
    record Published(int partition, long offset) {
    }

    /**
     * @throws RuntimeException when the broker did not acknowledge the record in time; the caller retries
     *     the same bytes later
     */
    Published publish(String topic, String key, String eventId, String payload);
}
