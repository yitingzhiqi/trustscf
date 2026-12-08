package io.github.yitingzhiqi.trustscf.spike.libs.messaging;

import io.github.yitingzhiqi.trustscf.spike.libs.idempotency.IdempotencyGuard;
import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

/**
 * Idempotent consumer. The idempotency record moves PROCESSING -> DONE only after
 * the processor succeeded, so:
 * <ul>
 *   <li>a redelivered, already processed event (same eventId) is acknowledged and skipped;</li>
 *   <li>a failed attempt releases the key and rethrows, and the redelivery is processed;</li>
 *   <li>a crash between processing and DONE lets the PROCESSING key expire, so the
 *       redelivery is processed again (at-least-once). Real processors must therefore
 *       be idempotent themselves, e.g. a unique business key in the same DB transaction.</li>
 * </ul>
 */
@Component
public class ReceivableEventListener {

    public static final String TOPIC = "trustscf.spike.receivable-events";
    static final Duration PROCESSING_TTL = Duration.ofSeconds(30);
    static final Duration DONE_TTL = Duration.ofDays(1);
    private static final Logger log = LoggerFactory.getLogger(ReceivableEventListener.class);

    private final IdempotencyGuard idempotencyGuard;
    private final ReceivableEventProcessor processor;

    public ReceivableEventListener(IdempotencyGuard idempotencyGuard, ReceivableEventProcessor processor) {
        this.idempotencyGuard = idempotencyGuard;
        this.processor = processor;
    }

    @KafkaListener(topics = TOPIC, groupId = "libs-compat-spike")
    void onEvent(ReceivableEvent event) {
        var key = "receivable-event:" + event.eventId();
        var attempt = idempotencyGuard.begin(key, PROCESSING_TTL);
        switch (attempt.claim()) {
            case DONE -> log.info("Skipping duplicate event {}", event.eventId());
            case IN_PROGRESS -> throw new EventInProgressException(event.eventId());
            case ACQUIRED -> {
                try {
                    processor.process(event);
                } catch (RuntimeException e) {
                    idempotencyGuard.abort(key, attempt.token());
                    throw e;
                }
                if (!idempotencyGuard.complete(key, attempt.token(), DONE_TTL)) {
                    log.warn("Idempotency key for event {} expired while processing", event.eventId());
                }
            }
        }
    }

    /** Thrown so the container's error handler retries later. */
    static final class EventInProgressException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        EventInProgressException(String eventId) {
            super("Event " + eventId + " is being processed by another attempt");
        }
    }
}
