package io.github.yitingzhiqi.trustscf.iot.ingest;

import static org.assertj.core.api.Assertions.assertThat;

import com.hivemq.client.mqtt.MqttClient;
import com.hivemq.client.mqtt.datatypes.MqttQos;
import com.hivemq.client.mqtt.mqtt5.Mqtt5BlockingClient;
import com.hivemq.client.mqtt.mqtt5.message.publish.Mqtt5Publish;
import io.github.yitingzhiqi.trustscf.iot.api.DeviceSignatures;
import io.github.yitingzhiqi.trustscf.iot.api.IotTopics;
import io.github.yitingzhiqi.trustscf.iot.api.TelemetryEvent;
import io.github.yitingzhiqi.trustscf.iot.api.TelemetryReading;
import io.micrometer.core.instrument.MeterRegistry;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.KeyPair;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.stream.LongStream;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.test.annotation.DirtiesContext;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.kafka.KafkaContainer;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "trustscf.iot.env=lane-it",
        "trustscf.iot.mqtt.enabled=false",
        "trustscf.iot.mqtt.workers=8"})
@Import({TestContainersConfig.class, MqttLaneIT.FaultConfig.class})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class MqttLaneIT {

    private static final int DEVICE_COUNT = 20;
    private static final int READINGS_PER_DEVICE = 50;
    private static final Duration WAIT = Duration.ofSeconds(45);

    @Autowired
    GenericContainer<?> emqx;

    @Autowired
    KafkaContainer kafka;

    @Autowired
    IotIngestProperties properties;

    @Autowired
    TelemetryProcessor processor;

    @Autowired
    DeviceKeyRegistry keys;

    @Autowired
    ControlledPublisher publisher;

    @Autowired
    MeterRegistry meters;

    @LocalServerPort
    int httpPort;

    private final JsonMapper json = KafkaTelemetryPublisher.telemetryJson(JsonMapper.builder().build());
    private AckRecordingSubscriber subscriber;
    private Mqtt5BlockingClient deviceClient;

    @BeforeEach
    void connect() {
        subscriber = new AckRecordingSubscriber();
        subscriber.start();
        deviceClient = MqttClient.builder().useMqttVersion5().identifier("lane-device-" + UUID.randomUUID())
                .serverHost(emqx.getHost()).serverPort(emqx.getMappedPort(1883)).buildBlocking();
        deviceClient.connect();
    }

    @AfterEach
    void disconnect() {
        if (deviceClient != null && deviceClient.getState().isConnected()) {
            deviceClient.disconnect();
        }
        if (subscriber != null) {
            subscriber.stop();
        }
    }

    @Test
    void keepsTwentyDeviceSequencesInKafkaWhenTheFirstSendFailsAndAcksFinishOutOfOrder() throws Exception {
        var devices = new LinkedHashMap<String, KeyPair>();
        for (int index = 0; index < DEVICE_COUNT; index++) {
            var deviceId = "BURST-" + index;
            devices.put(deviceId, register(deviceId));
        }
        String slow = "BURST-0";
        String fast = "BURST-1";
        assertThat(laneOf(slow)).isNotEqualTo(laneOf(fast));

        try (var consumer = startAtTail()) {
            long pubacksBefore = brokerPubacks();
            var firstSend = publisher.pauseAndFail(slow + ":1");
            publish(slow, devices.get(slow), 1);
            assertThat(firstSend.entered.await(15, TimeUnit.SECONDS)).isTrue();
            publish(fast, devices.get(fast), 1);

            // The second application acknowledgement returns before the first is called.
            assertThat(subscriber.nextAck()).isEqualTo(fast + ":1");
            assertThat(brokerPubacks()).as("HiveMQ is holding the second PUBACK").isEqualTo(pubacksBefore);
            firstSend.fail.countDown();

            var pendingAcks = new ArrayList<String>();
            for (long seq = 1; seq <= READINGS_PER_DEVICE; seq++) {
                for (var device : devices.entrySet()) {
                    var id = device.getKey();
                    if (seq != 1 || (!id.equals(slow) && !id.equals(fast))) {
                        publish(id, device.getValue(), seq);
                    }
                    if (seq != 1 || !id.equals(fast)) {
                        pendingAcks.add(id + ":" + seq);
                    }
                }
            }
            var acknowledged = subscriber.takeAcks(pendingAcks.size());
            assertThat(acknowledged).containsExactlyInAnyOrderElementsOf(pendingAcks);
            assertThat(firstSend.failed.getCount()).isZero();
            assertBrokerPubacks(pubacksBefore + DEVICE_COUNT * READINGS_PER_DEVICE);

            var events = kafkaEvents(consumer);
            assertThat(events).hasSize(DEVICE_COUNT * READINGS_PER_DEVICE);
            var expected = LongStream.rangeClosed(1, READINGS_PER_DEVICE).boxed().toList();
            for (String device : devices.keySet()) {
                var readings = events.stream().filter(event -> event.reading().deviceId().equals(device)).toList();
                assertThat(readings).extracting(event -> event.reading().seq()).containsExactlyElementsOf(expected);
                assertThat(readings).extracting(TelemetryEvent::eventId)
                        .containsExactlyElementsOf(expected.stream().map(seq -> device + ":" + seq).toList());
            }
        }
        assertPrometheusSeries();
    }

    @Test
    void stopRedeliversQueuedAndUnacknowledgedReadingsToANewInstanceWithoutKafkaDuplicates() throws Exception {
        String slow = "STOP-A";
        String fast = "STOP-B";
        var slowKeys = register(slow);
        var fastKeys = register(fast);
        assertThat(laneOf(slow)).isNotEqualTo(laneOf(fast));

        try (var consumer = startAtTail()) {
            long pubacksBefore = brokerPubacks();
            double duplicatesBefore = duplicateCount();
            var firstSend = publisher.pauseAndFail(slow + ":1");
            publish(slow, slowKeys, 1);
            assertThat(firstSend.entered.await(15, TimeUnit.SECONDS)).isTrue();
            publish(slow, slowKeys, 2);
            publish(fast, fastKeys, 1);
            assertThat(subscriber.nextAck()).isEqualTo(fast + ":1");
            var depth = meters.get("iot.ingest.lane.queue").tag("lane", Integer.toString(laneOf(slow))).gauge();
            await(() -> depth.value() == 1, "one reading is queued behind the paused send");
            assertThat(brokerPubacks()).as("the fast lane's application ACK is buffered").isEqualTo(pubacksBefore);

            var original = subscriber;
            original.stop();
            assertThat(firstSend.interrupted.getCount()).isZero();
            assertThat(original.acks).isEmpty();

            // The new object uses the same client ID and resumes the existing EMQX session.
            subscriber = new AckRecordingSubscriber();
            subscriber.start();
            assertThat(subscriber.takeAcks(3)).containsExactlyInAnyOrder(slow + ":1", slow + ":2", fast + ":1");
            assertThat(duplicateCount()).as("EMQX also redelivered the fast reading already in Kafka")
                    .isEqualTo(duplicatesBefore + 1);
            assertBrokerPubacks(pubacksBefore + 3);

            var events = kafkaEvents(consumer);
            assertThat(events).extracting(TelemetryEvent::eventId)
                    .containsExactlyInAnyOrder(slow + ":1", slow + ":2", fast + ":1");
            assertThat(events.stream().filter(event -> event.reading().deviceId().equals(slow)))
                    .extracting(event -> event.reading().seq()).containsExactly(1L, 2L);
        }
    }

    private int laneOf(String deviceId) {
        return Math.floorMod(deviceId.hashCode(), properties.mqtt().workers());
    }

    private KeyPair register(String deviceId) {
        var keyPair = DeviceSignatures.generateKeyPair();
        assertThat(keys.register(deviceId, DeviceSignatures.encodePublicKey(keyPair.getPublic())))
                .isEqualTo(DeviceKeyRegistry.Registration.CREATED);
        return keyPair;
    }

    private void publish(String deviceId, KeyPair keyPair, long seq) {
        var reading = new TelemetryReading(deviceId, "LANE-BATCH", seq, Instant.now(), 4.5, 88, 23.1, 113.3, 96);
        var payload = json.writeValueAsBytes(reading);
        var signature = DeviceSignatures.sign(keyPair.getPrivate(), payload);
        deviceClient.publishWith().topic(IotTopics.telemetry(properties.env(), deviceId))
                .qos(MqttQos.AT_LEAST_ONCE).payload(payload)
                .userProperties().add(TelemetryReading.SIGNATURE_PROPERTY, signature).applyUserProperties().send();
    }

    private KafkaConsumer<String, String> startAtTail() {
        var consumer = new KafkaConsumer<>(Map.of(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, kafka.getBootstrapServers(),
                ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false, ConsumerConfig.DEFAULT_API_TIMEOUT_MS_CONFIG, 15_000),
                new StringDeserializer(), new StringDeserializer());
        var partitions = consumer.partitionsFor(properties.kafkaTopic()).stream()
                .map(partition -> new TopicPartition(partition.topic(), partition.partition())).toList();
        assertThat(partitions).isNotEmpty();
        consumer.assign(partitions);
        consumer.seekToEnd(partitions);
        partitions.forEach(consumer::position);
        return consumer;
    }

    private List<TelemetryEvent> kafkaEvents(KafkaConsumer<String, String> consumer) {
        var endOffsets = consumer.endOffsets(consumer.assignment());
        var events = new ArrayList<TelemetryEvent>();
        long deadline = System.nanoTime() + WAIT.toNanos();
        while (endOffsets.entrySet().stream().anyMatch(end -> consumer.position(end.getKey()) < end.getValue())) {
            assertThat(System.nanoTime()).as("Kafka offset snapshot is fully consumed").isLessThan(deadline);
            for (var record : consumer.poll(Duration.ofMillis(200))) {
                var event = json.readValue(record.value(), TelemetryEvent.class);
                assertThat(record.key()).isEqualTo(event.reading().deviceId());
                events.add(event);
            }
        }
        return events;
    }

    private double duplicateCount() {
        return meters.get("iot.ingest.messages").tag("outcome", "duplicate").counter().count();
    }

    private long brokerPubacks() throws Exception {
        var metrics = emqx.execInContainer("/opt/emqx/bin/emqx", "ctl", "broker", "metrics");
        // EMQX 5.10.6 can exit 1 after printing valid counters.
        return metrics.getStdout().lines().filter(line -> line.startsWith("packets.puback.received "))
                .mapToLong(line -> Long.parseLong(line.substring(line.indexOf(':') + 1).trim())).findFirst()
                .orElseThrow(() -> new AssertionError("Missing EMQX PUBACK counter (CLI exit "
                        + metrics.getExitCode() + "): " + metrics.getStderr().trim()));
    }

    private void assertBrokerPubacks(long expected) throws Exception {
        long deadline = System.nanoTime() + WAIT.toNanos();
        long observed = brokerPubacks();
        while (observed < expected && System.nanoTime() < deadline) {
            Thread.sleep(50);
            observed = brokerPubacks();
        }
        assertThat(observed).as("PUBACK packets received by EMQX").isEqualTo(expected);
    }

    private void assertPrometheusSeries() throws Exception {
        try (var http = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).build()) {
            var request = HttpRequest.newBuilder(URI.create("http://localhost:" + httpPort + "/actuator/prometheus"))
                    .timeout(Duration.ofSeconds(5)).GET().build();
            var response = http.send(request, HttpResponse.BodyHandlers.ofString());
            assertThat(response.statusCode()).isEqualTo(200);
            var series = response.body().lines().toList();
            assertThat(series.stream().filter(line -> line.startsWith("iot_ingest_stage_duration_seconds_count{"))).hasSize(6);
            assertThat(series.stream().filter(line -> line.startsWith("iot_ingest_lane_queue{"))).hasSize(8);
            assertThat(series.stream().filter(line -> line.startsWith("iot_ingest_handle_duration_seconds_count{")))
                    .hasSize(1);
            for (var timer : List.of("iot_ingest_stage_duration_seconds", "iot_ingest_handle_duration_seconds")) {
                for (var quantile : List.of("0.5", "0.99")) {
                    assertThat(series).anyMatch(line -> line.startsWith(timer + "{")
                            && line.contains("quantile=\"" + quantile + "\""));
                }
            }
        }
    }

    private static void await(BooleanSupplier condition, String description) throws InterruptedException {
        long deadline = System.nanoTime() + WAIT.toNanos();
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        assertThat(condition.getAsBoolean()).as(description).isTrue();
    }

    private final class AckRecordingSubscriber extends MqttTelemetrySubscriber {
        final BlockingQueue<String> acks = new LinkedBlockingQueue<>();

        AckRecordingSubscriber() {
            super(MqttLaneIT.this.properties, MqttLaneIT.this.processor, MqttLaneIT.this.meters);
        }

        @Override
        void acknowledge(Mqtt5Publish publish) {
            super.acknowledge(publish);
            acks.add(json.readValue(publish.getPayloadAsBytes(), TelemetryReading.class).eventId());
        }

        String nextAck() throws InterruptedException {
            var id = acks.poll(WAIT.toSeconds(), TimeUnit.SECONDS);
            assertThat(id).as("application acknowledgement").isNotNull();
            return id;
        }

        List<String> takeAcks(int count) throws InterruptedException {
            var ids = new ArrayList<String>(count);
            long deadline = System.nanoTime() + WAIT.toNanos();
            for (int index = 0; index < count; index++) {
                var id = acks.poll(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
                assertThat(id).as("application acknowledgement %s of %s", index + 1, count).isNotNull();
                ids.add(id);
            }
            return ids;
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class FaultConfig {
        @Bean
        @Primary
        ControlledPublisher controlledPublisher(@Qualifier("telemetryPublisher") TelemetryPublisher delegate) {
            return new ControlledPublisher(delegate);
        }
    }

    static final class ControlledPublisher implements TelemetryPublisher {
        private final TelemetryPublisher delegate;
        private final AtomicReference<PausedSend> nextFailure = new AtomicReference<>();

        ControlledPublisher(TelemetryPublisher delegate) {
            this.delegate = delegate;
        }

        PausedSend pauseAndFail(String eventId) {
            var send = new PausedSend(eventId);
            assertThat(nextFailure.compareAndSet(null, send)).isTrue();
            return send;
        }

        @Override
        public void publish(TelemetryEvent event) {
            var send = nextFailure.get();
            if (send != null && send.eventId.equals(event.eventId()) && nextFailure.compareAndSet(send, null)) {
                send.entered.countDown();
                try {
                    if (!send.fail.await(WAIT.toSeconds(), TimeUnit.SECONDS)) {
                        throw new AssertionError("Timed out waiting to trigger the Kafka send failure");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    send.interrupted.countDown();
                    throw new IllegalStateException("Interrupted before sending to Kafka", e);
                }
                send.failed.countDown();
                throw new IllegalStateException("Injected failure before sending to Kafka");
            }
            delegate.publish(event);
        }
    }

    private static final class PausedSend {
        final String eventId;
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch fail = new CountDownLatch(1);
        final CountDownLatch failed = new CountDownLatch(1);
        final CountDownLatch interrupted = new CountDownLatch(1);

        PausedSend(String eventId) {
            this.eventId = eventId;
        }
    }
}
