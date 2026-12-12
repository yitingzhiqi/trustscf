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
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.kafka.core.KafkaAdmin;
import org.springframework.test.annotation.DirtiesContext;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.kafka.KafkaContainer;
import tools.jackson.databind.json.JsonMapper;

/**
 * The whole path on real EMQX 5.10, Kafka 4.3 and Redis 8.4: a device publishes signed readings
 * with QoS 1, iot-ingest verifies them and writes each one to Kafka exactly once, including when
 * the broker redelivers a message whose PUBACK was lost.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "trustscf.iot.env=it",
        // The test wires its own subscriber (below) to be able to drop one PUBACK.
        "trustscf.iot.mqtt.enabled=false"})
@Import({TestContainersConfig.class, IotIngestIT.LossyAckConfig.class})
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class IotIngestIT {

    private static final String TOPIC = IotTopics.telemetryKafka("it");

    /** Subscriber that skips the PUBACK of chosen event ids, like an instance dying right after the Kafka write. */
    static class LossyAckSubscriber extends MqttTelemetrySubscriber {
        final Set<String> dropAckFor = ConcurrentHashMap.newKeySet();
        final Set<String> droppedAcks = ConcurrentHashMap.newKeySet();
        private final JsonMapper json = JsonMapper.builder().build();

        LossyAckSubscriber(IotIngestProperties properties, TelemetryProcessor processor, MeterRegistry meters) {
            super(properties, processor, meters);
        }

        @Override
        void acknowledge(Mqtt5Publish publish) {
            var eventId = json.readValue(publish.getPayloadAsBytes(), TelemetryReading.class).eventId();
            if (dropAckFor.remove(eventId)) {
                droppedAcks.add(eventId);
                return;
            }
            super.acknowledge(publish);
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class LossyAckConfig {
        @Bean
        LossyAckSubscriber lossyAckSubscriber(IotIngestProperties properties, TelemetryProcessor processor,
                MeterRegistry meters) {
            return new LossyAckSubscriber(properties, processor, meters);
        }
    }

    @LocalServerPort
    int port;

    @Autowired
    GenericContainer<?> emqx;

    @Autowired
    KafkaContainer kafkaContainer;

    @Autowired
    KafkaAdmin kafkaAdmin;

    @Autowired
    LossyAckSubscriber subscriber;

    @Autowired
    MeterRegistry meters;

    @Autowired
    IotIngestProperties properties;

    private final JsonMapper json = KafkaTelemetryPublisher.telemetryJson(JsonMapper.builder().build());
    private final HttpClient http = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).build();
    private final List<TelemetryEvent> received = new ArrayList<>();
    private KafkaConsumer<String, String> consumer;
    private Mqtt5BlockingClient device;

    @BeforeAll
    void connect() {
        consumer = new KafkaConsumer<>(Map.of(
                ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, kafkaContainer.getBootstrapServers(),
                ConsumerConfig.GROUP_ID_CONFIG, "it-" + UUID.randomUUID(),
                ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest"),
                new StringDeserializer(), new StringDeserializer());
        consumer.subscribe(List.of(TOPIC));
        device = MqttClient.builder().useMqttVersion5().identifier("it-device-" + UUID.randomUUID())
                .serverHost(emqx.getHost()).serverPort(emqx.getMappedPort(1883)).buildBlocking();
        device.connect();
    }

    @AfterAll
    void close() {
        device.disconnect();
        consumer.close();
    }

    private int register(String deviceId, String publicKey) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/iot/devices/" + deviceId + "/public-key"))
                .header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString("{\"publicKey\":\"" + publicKey + "\"}")).build();
        return http.send(request, HttpResponse.BodyHandlers.ofString()).statusCode();
    }

    private KeyPair newDevice(String deviceId) throws Exception {
        var keys = DeviceSignatures.generateKeyPair();
        assertThat(register(deviceId, DeviceSignatures.encodePublicKey(keys.getPublic()))).isEqualTo(201);
        return keys;
    }

    private byte[] publish(String deviceId, KeyPair keys, long seq) {
        var payload = json.writeValueAsBytes(new TelemetryReading(deviceId, "BATCH-00000", seq, Instant.now(),
                4.5, 88.0, 23.1, 113.3, 96.0));
        publishRaw(deviceId, payload, DeviceSignatures.sign(keys.getPrivate(), payload));
        return payload;
    }

    private void publishRaw(String deviceId, byte[] payload, String signature) {
        device.publishWith().topic(IotTopics.telemetry("it", deviceId)).qos(MqttQos.AT_LEAST_ONCE)
                .payload(payload)
                .userProperties().add(TelemetryReading.SIGNATURE_PROPERTY, signature).applyUserProperties()
                .send();
    }

    /** Polls Kafka for {@code wait} and returns every event of this device seen so far. */
    private List<TelemetryEvent> eventsOf(String deviceId, Duration wait) {
        var deadline = System.nanoTime() + wait.toNanos();
        while (System.nanoTime() < deadline) {
            for (var record : consumer.poll(Duration.ofMillis(200))) {
                received.add(json.readValue(record.value(), TelemetryEvent.class));
                assertThat(record.key()).isEqualTo(json.readValue(record.value(), TelemetryEvent.class).reading().deviceId());
            }
        }
        return received.stream().filter(e -> e.reading().deviceId().equals(deviceId)).toList();
    }

    private double count(String outcome) {
        var counter = meters.find("iot.ingest.messages").tag("outcome", outcome).counter();
        return counter == null ? 0 : counter.count();
    }

    @Test
    void topicIsCreatedWithTheEnvironmentPrefix() {
        assertThat(kafkaAdmin.describeTopics(TOPIC)).containsKey("it.trustscf.iot.telemetry");
    }

    @Test
    void mqttClientIdCarriesTheEnvironment() {
        assertThat(properties.mqtt().clientId()).startsWith("it-").hasSizeGreaterThan("it-".length());
    }

    @Test
    void signedReadingsReachKafkaOnceEachEvenWhenTheDeviceResendsThem() throws Exception {
        var deviceId = "DEV-A";
        var keys = newDevice(deviceId);

        for (long seq = 1; seq <= 3; seq++) {
            publish(deviceId, keys, seq);
        }
        var first = publish(deviceId, keys, 4);
        // Device-side QoS 1 retry: same bytes, same signature, published again.
        publishRaw(deviceId, first, DeviceSignatures.sign(keys.getPrivate(), first));
        publishRaw(deviceId, first, DeviceSignatures.sign(keys.getPrivate(), first));

        var events = eventsOf(deviceId, Duration.ofSeconds(8));

        assertThat(events).extracting(TelemetryEvent::eventId)
                .containsExactlyInAnyOrder("DEV-A:1", "DEV-A:2", "DEV-A:3", "DEV-A:4");
        assertThat(events).allSatisfy(e -> assertThat(DeviceSignatures.verify(keys.getPublic(),
                java.util.Base64.getDecoder().decode(e.rawPayload()), e.signature())).isTrue());
    }

    @Test
    void brokerRedeliveryAfterALostPubackDoesNotDuplicateTheKafkaRecord() throws Exception {
        var deviceId = "DEV-B";
        var keys = newDevice(deviceId);
        subscriber.dropAckFor.add("DEV-B:1");

        publish(deviceId, keys, 1);
        assertThat(eventsOf(deviceId, Duration.ofSeconds(5))).hasSize(1);
        assertThat(subscriber.droppedAcks).containsExactly("DEV-B:1");
        double duplicatesBefore = count("duplicate");

        // Reconnect with the same client id and cleanStart=false: EMQX resends the unacknowledged message.
        subscriber.stop();
        subscriber.start();

        var deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
        while (count("duplicate") == duplicatesBefore && System.nanoTime() < deadline) {
            Thread.sleep(100);
        }
        assertThat(count("duplicate")).as("the broker redelivered and it was recognised").isGreaterThan(duplicatesBefore);
        assertThat(eventsOf(deviceId, Duration.ofSeconds(3))).extracting(TelemetryEvent::eventId).containsExactly("DEV-B:1");
    }

    @Test
    void invalidSignaturesAndUnknownDevicesAreRejectedAndCounted() throws Exception {
        var deviceId = "DEV-C";
        var keys = newDevice(deviceId);
        var attacker = DeviceSignatures.generateKeyPair();
        double badBefore = count("bad_signature");
        double unknownBefore = count("unknown_device");

        var payload = json.writeValueAsBytes(new TelemetryReading(deviceId, "B", 1, Instant.now(), 30, 10, 0, 0, 1));
        publishRaw(deviceId, payload, DeviceSignatures.sign(attacker.getPrivate(), payload));
        publishRaw(deviceId, payload, "bm90LWEtc2lnbmF0dXJl");
        var stranger = json.writeValueAsBytes(new TelemetryReading("DEV-NOBODY", "B", 1, Instant.now(), 4, 80, 0, 0, 1));
        publishRaw("DEV-NOBODY", stranger, DeviceSignatures.sign(attacker.getPrivate(), stranger));
        publish(deviceId, keys, 1);

        var events = eventsOf(deviceId, Duration.ofSeconds(6));

        assertThat(events).extracting(TelemetryEvent::eventId).containsExactly("DEV-C:1");
        assertThat(events.getFirst().reading().temperature()).isEqualTo(4.5);
        assertThat(eventsOf("DEV-NOBODY", Duration.ZERO)).isEmpty();
        assertThat(count("bad_signature") - badBefore).isEqualTo(2);
        assertThat(count("unknown_device") - unknownBefore).isEqualTo(1);
    }

    @Test
    void keyRegistrationIsIdempotentAndNeverReplacesAKey() throws Exception {
        var keys = DeviceSignatures.generateKeyPair();
        var publicKey = DeviceSignatures.encodePublicKey(keys.getPublic());
        var other = DeviceSignatures.encodePublicKey(DeviceSignatures.generateKeyPair().getPublic());

        assertThat(register("DEV-D", publicKey)).isEqualTo(201);
        assertThat(register("DEV-D", publicKey)).isEqualTo(200);
        assertThat(register("DEV-D", other)).isEqualTo(409);
        assertThat(register("DEV-E", "bm90LWEta2V5")).isEqualTo(400);
        assertThat(register("DEV%2BE", publicKey)).isEqualTo(400);
    }
}
