package io.github.yitingzhiqi.trustscf.iot.ingest;

import io.github.yitingzhiqi.trustscf.iot.api.TelemetryEvent;
import java.time.Duration;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.springframework.kafka.core.KafkaTemplate;
import tools.jackson.databind.json.JsonMapper;

/**
 * Writes one JSON event per reading, keyed by device id, and waits for the broker's ack
 * (acks=all, idempotent producer: see application.yml) before returning, so the MQTT message is
 * only acknowledged once Kafka has it.
 */
class KafkaTelemetryPublisher implements TelemetryPublisher {

    private final KafkaTemplate<String, String> kafka;
    private final JsonMapper json;
    private final String topic;
    private final Duration timeout;

    KafkaTelemetryPublisher(KafkaTemplate<String, String> kafka, JsonMapper json, String topic, Duration timeout) {
        this.kafka = kafka;
        this.json = json;
        this.topic = topic;
        this.timeout = timeout;
    }

    @Override
    public void publish(TelemetryEvent event) {
        var value = json.writeValueAsString(event);
        try {
            kafka.send(topic, event.reading().deviceId(), value).get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while writing " + event.eventId() + " to Kafka", e);
        } catch (ExecutionException | TimeoutException e) {
            throw new IllegalStateException("Kafka did not confirm " + event.eventId(), e);
        }
    }
}
