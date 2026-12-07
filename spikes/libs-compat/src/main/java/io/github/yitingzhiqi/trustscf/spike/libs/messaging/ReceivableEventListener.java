package io.github.yitingzhiqi.trustscf.spike.libs.messaging;

import io.github.yitingzhiqi.trustscf.spike.libs.idempotency.IdempotencyGuard;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

/** Idempotent consumer: a redelivered event (same eventId) is acknowledged but not processed twice. */
@Component
public class ReceivableEventListener {

    public static final String TOPIC = "trustscf.spike.receivable-events";
    private static final Logger log = LoggerFactory.getLogger(ReceivableEventListener.class);

    private final IdempotencyGuard idempotencyGuard;
    private final List<ReceivableEvent> processed = new CopyOnWriteArrayList<>();

    public ReceivableEventListener(IdempotencyGuard idempotencyGuard) {
        this.idempotencyGuard = idempotencyGuard;
    }

    @KafkaListener(topics = TOPIC, groupId = "libs-compat-spike")
    void onEvent(ReceivableEvent event) {
        if (!idempotencyGuard.firstTime("receivable-event:" + event.eventId(), Duration.ofDays(1))) {
            log.info("Skipping duplicate event {}", event.eventId());
            return;
        }
        processed.add(event);
    }

    public List<ReceivableEvent> processed() {
        return List.copyOf(processed);
    }
}
