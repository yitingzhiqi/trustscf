package io.github.yitingzhiqi.trustscf.iot.ingest;

import com.hivemq.client.mqtt.MqttClient;
import com.hivemq.client.mqtt.MqttGlobalPublishFilter;
import com.hivemq.client.mqtt.datatypes.MqttQos;
import com.hivemq.client.mqtt.mqtt5.Mqtt5BlockingClient;
import com.hivemq.client.mqtt.mqtt5.message.publish.Mqtt5Publish;
import io.github.yitingzhiqi.trustscf.iot.api.IotTopics;
import io.github.yitingzhiqi.trustscf.iot.api.TelemetryReading;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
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
 * <p>One receiver routes devices to bounded FIFO lanes. Each lane processes one message at a time
 * and retries it in place, preserving the order of readings received for any one device.
 */
class MqttTelemetrySubscriber implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(MqttTelemetrySubscriber.class);
    private static final Duration MAX_BACKOFF = Duration.ofSeconds(5);
    private static final Duration STOP_TIMEOUT = Duration.ofSeconds(10);

    private record Delivery(Mqtt5Publish publish, long receivedNanos) {
    }

    private record Lane(ArrayBlockingQueue<Delivery> queue, Thread worker, Gauge depth) {
    }

    private final IotIngestProperties properties;
    private final TelemetryProcessor processor;
    private final Timer handleDuration;
    private final MeterRegistry meters;
    private volatile boolean running;
    private Mqtt5BlockingClient client;
    private Mqtt5BlockingClient.Mqtt5Publishes publishes;
    private Thread receiver;
    private List<Lane> lanes = List.of();

    MqttTelemetrySubscriber(IotIngestProperties properties, TelemetryProcessor processor, MeterRegistry meters) {
        this.properties = properties;
        this.processor = processor;
        this.meters = meters;
        handleDuration = Timer.builder("iot.ingest.handle.duration")
                .description("Time from receive to acknowledge returning, excluding the client's wait to send PUBACK in order")
                .publishPercentiles(0.5, 0.99)
                .register(meters);
    }

    @Override
    public synchronized void start() {
        if (running) {
            return;
        }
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
        startReceiving(publishes);
        log.info("Subscribed to {} as {} on {}:{} with {} device lanes",
                filter, mqtt.clientId(), mqtt.host(), mqtt.port(), mqtt.workers());
    }

    void startReceiving(Mqtt5BlockingClient.Mqtt5Publishes stream) {
        publishes = stream;
        running = true;
        var mqtt = properties.mqtt();
        var newLanes = new ArrayList<Lane>(mqtt.workers());
        for (int index = 0; index < mqtt.workers(); index++) {
            var queue = new ArrayBlockingQueue<Delivery>(mqtt.laneCapacity());
            var depth = Gauge.builder("iot.ingest.lane.queue", queue, ArrayBlockingQueue::size)
                    .description("Number of telemetry messages waiting in this device lane")
                    .tag("lane", Integer.toString(index))
                    .register(meters);
            var worker = Thread.ofPlatform().name("mqtt-telemetry-lane-" + index).start(() -> work(queue));
            newLanes.add(new Lane(queue, worker, depth));
        }
        var activeLanes = List.copyOf(newLanes);
        lanes = activeLanes;
        receiver = Thread.ofPlatform().name("mqtt-telemetry").start(() -> receive(stream, activeLanes));
    }

    private void receive(Mqtt5BlockingClient.Mqtt5Publishes stream, List<Lane> activeLanes) {
        while (running && !Thread.currentThread().isInterrupted()) {
            try {
                var next = stream.receive(500, TimeUnit.MILLISECONDS);
                if (next.isPresent()) {
                    var delivery = new Delivery(next.get(), System.nanoTime());
                    var topic = delivery.publish().getTopic().toString();
                    var deviceId = Objects.requireNonNullElse(IotTopics.deviceIdOf(properties.env(), topic), "");
                    var lane = activeLanes.get(Math.floorMod(deviceId.hashCode(), activeLanes.size()));
                    lane.queue().put(delivery);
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

    private void work(ArrayBlockingQueue<Delivery> queue) {
        while (running && !Thread.currentThread().isInterrupted()) {
            try {
                var delivery = queue.take();
                handle(delivery.publish(), delivery.receivedNanos());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (RuntimeException e) {
                if (running) {
                    log.error("MQTT lane failed; continuing", e);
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
        while (running && !Thread.currentThread().isInterrupted()) {
            try {
                if (processor.process(topic, payload, signature).result() != IngestOutcome.Result.RETRY) {
                    if (running && !Thread.currentThread().isInterrupted()) {
                        acknowledge(publish);
                        handleDuration.record(System.nanoTime() - receivedNanos, TimeUnit.NANOSECONDS);
                    }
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

    /** Confirms processing to HiveMQ, which sends PUBACKs in receive order. */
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
    public synchronized void stop() {
        running = false;
        long deadline = System.nanoTime() + STOP_TIMEOUT.toNanos();
        try {
            try {
                if (receiver != null) {
                    receiver.interrupt();
                    joinUntil(receiver, deadline);
                }
            } finally {
                for (var lane : lanes) {
                    lane.worker().interrupt();
                }
            }
            for (var lane : lanes) {
                joinUntil(lane.worker(), deadline);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        // Leave pending messages unacknowledged for the broker to redeliver.
        for (var lane : lanes) {
            meters.remove(lane.depth());
        }
        lanes = List.of();
        receiver = null;
        if (publishes != null) {
            publishes.close();
            publishes = null;
        }
        if (client != null && client.getState().isConnected()) {
            client.disconnect();
        }
        client = null;
    }

    private static void joinUntil(Thread thread, long deadline) throws InterruptedException {
        long remaining = Math.max(0, deadline - System.nanoTime());
        if (!thread.join(Duration.ofNanos(remaining))) {
            log.warn("MQTT thread {} did not stop before the deadline", thread.getName());
        }
    }

    @Override
    public boolean isRunning() {
        return running;
    }
}
