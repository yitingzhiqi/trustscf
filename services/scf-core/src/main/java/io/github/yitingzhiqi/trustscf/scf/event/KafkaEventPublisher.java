package io.github.yitingzhiqi.trustscf.scf.event;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;

/**
 * Publishes through the idempotent producer (acks=all, see application.yml) and blocks until the broker
 * answers. The event id also travels as header {@value #EVENT_ID_HEADER}, so a consumer can deduplicate
 * without parsing the payload.
 */
class KafkaEventPublisher implements EventPublisher {

    static final String EVENT_ID_HEADER = "eventId";

    private final KafkaTemplate<String, String> template;
    private final Duration timeout;

    KafkaEventPublisher(KafkaTemplate<String, String> template, Duration timeout) {
        this.template = template;
        this.timeout = timeout;
    }

    @Override
    public Published publish(String topic, String key, String eventId, String payload) {
        var record = new ProducerRecord<String, String>(topic, key, payload);
        record.headers().add(EVENT_ID_HEADER, eventId.getBytes(StandardCharsets.UTF_8));
        try {
            SendResult<String, String> result = template.send(record).get(timeout.toMillis(), TimeUnit.MILLISECONDS);
            return new Published(result.getRecordMetadata().partition(), result.getRecordMetadata().offset());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while publishing " + eventId, e);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            throw new IllegalStateException("Kafka did not take " + eventId + ": " + cause.getMessage(), cause);
        } catch (TimeoutException e) {
            throw new IllegalStateException("Kafka did not acknowledge " + eventId + " within " + timeout, e);
        }
    }
}
