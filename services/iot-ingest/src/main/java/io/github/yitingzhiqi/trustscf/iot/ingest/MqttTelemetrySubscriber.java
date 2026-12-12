package io.github.yitingzhiqi.trustscf.iot.ingest;

import com.hivemq.client.mqtt.MqttClient;
import com.hivemq.client.mqtt.MqttGlobalPublishFilter;
import com.hivemq.client.mqtt.datatypes.MqttQos;
import com.hivemq.client.mqtt.mqtt5.Mqtt5BlockingClient;
import com.hivemq.client.mqtt.mqtt5.message.publish.Mqtt5Publish;
import io.github.yitingzhiqi.trustscf.iot.api.IotTopics;
import io.github.yitingzhiqi.trustscf.iot.api.TelemetryReading;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;

/**
 * Subscribes to every device's telemetry topic with QoS 1 and <b>manual acknowledgement</b>: the
 * PUBACK for a message is sent only after {@link TelemetryProcessor} has decided on it, which for
 * accepted readings means after Kafka confirmed the write. If this instance dies before the
 * PUBACK, the broker resends the message (persistent session, or another member of the shared
 * subscription), and the idempotency key turns the resend into a DUPLICATE instead of a second
 * Kafka record.
 *
 * <p>One thread, one message at a time, so per-device order is kept. That caps throughput at
 * roughly one Kafka round trip per message: enough for P1 (function and idempotency); the
 * 10 000-device target is P5's job (batching or several consumer threads per partition of devices).
 */
class MqttTelemetrySubscriber implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(MqttTelemetrySubscriber.class);
    private static final Duration MAX_BACKOFF = Duration.ofSeconds(5);

    private final IotIngestProperties properties;
    private final TelemetryProcessor processor;
    private final Timer handleDuration;
    private volatile boolean running;
    private Mqtt5BlockingClient client;
    private Mqtt5BlockingClient.Mqtt5Publishes publishes;
    private Thread worker;

    MqttTelemetrySubscriber(IotIngestProperties properties, TelemetryProcessor processor, MeterRegistry meters) {
        this.properties = properties;
        this.processor = processor;
        handleDuration = Timer.builder("iot.ingest.handle.duration")
                .description("Time from receive to acknowledge returning, excluding the client's wait to send PUBACK in order")
                .publishPercentiles(0.5, 0.99)
                .register(meters);
    }

    @Override
    public void start() {
        var mqtt = properties.mqtt();
        var builder = MqttClient.builder().useMqttVersion5()
                .identifier(mqtt.clientId())
                .serverHost(mqtt.host())
                .serverPort(mqtt.port())
                .automaticReconnect().initialDelay(500, TimeUnit.MILLISECONDS).maxDelay(10, TimeUnit.SECONDS)
                .applyAutomaticReconnect();
        if (mqtt.username() != null && !mqtt.username().isBlank()) {
            builder = builder.simpleAuth().username(mqtt.username())
                    .password(mqtt.password() == null ? new byte[0] : mqtt.password().getBytes(StandardCharsets.UTF_8))
                    .applySimpleAuth();
        }
        client = builder.buildBlocking();
        // Register the stream before connecting, so messages resent on session resumption are not dropped.
        publishes = client.publishes(MqttGlobalPublishFilter.ALL, true);
        client.connectWith()
                .cleanStart(false)
                .sessionExpiryInterval(mqtt.sessionExpiry().toSeconds())
                .send();
        var filter = "$share/" + mqtt.sharedGroup() + "/" + IotTopics.telemetryFilter(properties.env());
        client.subscribeWith().topicFilter(filter).qos(MqttQos.AT_LEAST_ONCE).send();
        running = true;
        worker = Thread.ofPlatform().name("mqtt-telemetry").start(this::loop);
        log.info("Subscribed to {} as {} on {}:{}", filter, mqtt.clientId(), mqtt.host(), mqtt.port());
    }

    private void loop() {
        while (running) {
            try {
                var next = publishes.receive(500, TimeUnit.MILLISECONDS);
                if (next.isPresent()) {
                    handle(next.get(), System.nanoTime());
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (RuntimeException e) {
                if (running) {
                    log.error("MQTT receive loop failed; continuing", e);
                }
            }
        }
    }

    /**
     * Retries the same message (Kafka failure, or another attempt holds its claim) until it is
     * decided, then sends the PUBACK.
     */
    private void handle(Mqtt5Publish publish, long receivedNanos) throws InterruptedException {
        var topic = publish.getTopic().toString();
        var payload = publish.getPayloadAsBytes();
        var signature = signatureOf(publish);
        var backoff = Duration.ofMillis(200);
        while (running) {
            try {
                if (processor.process(topic, payload, signature).result() != IngestOutcome.Result.RETRY) {
                    acknowledge(publish);
                    handleDuration.record(System.nanoTime() - receivedNanos, TimeUnit.NANOSECONDS);
                    return;
                }
                log.debug("Telemetry on {} is being processed elsewhere, retrying in {} ms", topic, backoff.toMillis());
            } catch (RuntimeException e) {
                log.warn("Could not forward telemetry from {}, retrying in {} ms", topic, backoff.toMillis(), e);
            }
            Thread.sleep(backoff.toMillis());
            backoff = backoff.multipliedBy(2).compareTo(MAX_BACKOFF) > 0 ? MAX_BACKOFF : backoff.multipliedBy(2);
        }
        // Shutting down without a PUBACK: the broker resends it to this session or another member.
    }

    /** Sends the PUBACK. Package-private so the integration test can simulate a lost PUBACK. */
    void acknowledge(Mqtt5Publish publish) {
        publish.acknowledge();
    }

    private static String signatureOf(Mqtt5Publish publish) {
        for (var property : publish.getUserProperties().asList()) {
            if (TelemetryReading.SIGNATURE_PROPERTY.equals(property.getName().toString())) {
                return property.getValue().toString();
            }
        }
        return null;
    }

    @Override
    public void stop() {
        running = false;
        if (worker != null) {
            try {
                worker.join(Duration.ofSeconds(10));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        if (publishes != null) {
            publishes.close();
        }
        if (client != null && client.getState().isConnected()) {
            client.disconnect();
        }
    }

    @Override
    public boolean isRunning() {
        return running;
    }
}
