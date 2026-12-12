package io.github.yitingzhiqi.trustscf.iot.ingest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.github.yitingzhiqi.trustscf.common.idempotency.IdempotencyGuard;
import io.github.yitingzhiqi.trustscf.common.idempotency.InMemoryIdempotencyStore;
import io.github.yitingzhiqi.trustscf.iot.api.DeviceSignatures;
import io.github.yitingzhiqi.trustscf.iot.api.IotTopics;
import io.github.yitingzhiqi.trustscf.iot.api.TelemetryEvent;
import io.github.yitingzhiqi.trustscf.iot.api.TelemetryReading;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.PublicKey;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.kafka.core.KafkaTemplate;
import tools.jackson.databind.json.JsonMapper;

class TelemetryProcessorTest {

    private static final Instant NOW = Instant.parse("2026-12-09T08:00:00Z");
    private static final String DEVICE = "DEV-000001";

    private final JsonMapper json = KafkaTelemetryPublisher.telemetryJson(JsonMapper.builder().build());
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final MutableClock clock = new MutableClock(NOW);
    private final FakeKeys keys = new FakeKeys();
    private final RecordingPublisher kafka = new RecordingPublisher();
    private final IotIngestProperties properties = new IotIngestProperties("dev", Duration.ofHours(24),
            Duration.ofMinutes(5), Duration.ofSeconds(30), 4096, 3, Duration.ofSeconds(10),
            new IotIngestProperties.Mqtt(false, "localhost", 1883, "test", "iot-ingest", null, null, Duration.ofHours(1),
                    Integer.getInteger("trustscf.iot.mqtt.workers", 8), 256));
    private KeyPair device;
    private TelemetryProcessor processor;

    @BeforeEach
    void setUp() {
        device = DeviceSignatures.generateKeyPair();
        keys.put(DEVICE, device.getPublic());
        var guard = new IdempotencyGuard(new InMemoryIdempotencyStore(clock), "idem:iot-ingest:");
        processor = new TelemetryProcessor(properties, keys, guard, kafka, json, clock, meters);
    }

    private TelemetryReading reading(long seq, Instant ts) {
        return new TelemetryReading(DEVICE, "BATCH-00000", seq, ts, 4.2, 88.5, 23.1, 113.2, 95.0);
    }

    private byte[] payload(TelemetryReading reading) {
        return json.writeValueAsBytes(reading);
    }

    private IngestOutcome send(byte[] payload) {
        return processor.process(IotTopics.telemetry("dev", DEVICE), payload, DeviceSignatures.sign(device.getPrivate(), payload));
    }

    private double count(IngestOutcome outcome) {
        return meters.get("iot.ingest.messages").tag("outcome", outcome.name().toLowerCase()).counter().count();
    }

    @Test
    void validReadingIsForwardedWithItsRawPayloadAndSignature() {
        var payload = payload(reading(1, NOW));
        var signature = DeviceSignatures.sign(device.getPrivate(), payload);

        var outcome = processor.process(IotTopics.telemetry("dev", DEVICE), payload, signature);

        assertThat(outcome).isEqualTo(IngestOutcome.ACCEPTED);
        assertThat(kafka.events).singleElement().satisfies(event -> {
            assertThat(event.eventId()).isEqualTo("DEV-000001:1");
            assertThat(event.schemaVersion()).isEqualTo(1);
            assertThat(event.reading()).isEqualTo(reading(1, NOW));
            assertThat(event.receivedAt()).isEqualTo(NOW);
            assertThat(Base64.getDecoder().decode(event.rawPayload())).isEqualTo(payload);
            assertThat(event.signature()).isEqualTo(signature);
            // Anyone holding only the public key can re-verify the forwarded evidence.
            assertThat(DeviceSignatures.verify(device.getPublic(), Base64.getDecoder().decode(event.rawPayload()),
                    event.signature())).isTrue();
        });
        assertThat(count(IngestOutcome.ACCEPTED)).isEqualTo(1);
    }

    @Test
    void acceptedReadingRecordsAllSixStages() {
        assertThat(send(payload(reading(1, NOW)))).isEqualTo(IngestOutcome.ACCEPTED);

        for (var stage : List.of("key", "verify", "parse", "claim", "publish", "complete")) {
            assertThat(meters.get("iot.ingest.stage.duration").tag("stage", stage).timer().count())
                    .as(stage).isEqualTo(1);
        }
    }

    @Test
    void transportEndIsForwardedThroughTheKafkaPublisherWithoutChangingThePayload() {
        KafkaTemplate<String, String> template = mock();
        var publisher = new KafkaTelemetryPublisher(template, JsonMapper.builder().build(), "telemetry", Duration.ofSeconds(1));
        var value = ArgumentCaptor.forClass(String.class);
        when(template.send(eq("telemetry"),
                eq(DEVICE), anyString()))
                .thenReturn(CompletableFuture.completedFuture(null));
        var guard = new IdempotencyGuard(new InMemoryIdempotencyStore(clock), "idem:iot-ingest:");
        processor = new TelemetryProcessor(properties, keys, guard, publisher, json, clock, meters);

        var marked = new TelemetryReading(DEVICE, "BATCH-00000", 1, NOW, 4.2, 88.5, 23.1, 113.2, 95.0, true);
        var markedBytes = payload(marked);
        var legacyBytes = payload(reading(2, NOW));
        assertThat(send(markedBytes)).isEqualTo(IngestOutcome.ACCEPTED);
        assertThat(send(markedBytes)).isEqualTo(IngestOutcome.DUPLICATE);
        assertThat(send(legacyBytes)).isEqualTo(IngestOutcome.ACCEPTED);
        verify(template, times(2)).send(
                eq("telemetry"), eq(DEVICE), value.capture());

        var markedEvent = json.readValue(value.getAllValues().getFirst(), TelemetryEvent.class);
        assertThat(markedEvent.reading().transportEnd()).isTrue();
        assertThat(markedEvent.schemaVersion()).isEqualTo(1);
        assertThat(Base64.getDecoder().decode(markedEvent.rawPayload())).isEqualTo(markedBytes);

        // Construct the old envelope from the original nine fields, in their original order.
        var legacyReading = json.readTree("""
                {"deviceId":"DEV-000001","batchId":"BATCH-00000","seq":2,"ts":"2026-12-09T08:00:00Z",
                 "temperature":4.2,"humidity":88.5,"latitude":23.1,"longitude":113.2,"battery":95.0}""");
        var legacyEvent = json.createObjectNode().put("schemaVersion", 1).put("eventId", DEVICE + ":2")
                .put("receivedAt", NOW.toString());
        legacyEvent.set("reading", legacyReading);
        legacyEvent.put("rawPayload", Base64.getEncoder().encodeToString(legacyBytes));
        legacyEvent.put("signature", DeviceSignatures.sign(device.getPrivate(), legacyBytes));
        assertThat(value.getAllValues().getLast()).isEqualTo(json.writeValueAsString(legacyEvent));
    }

    @Test
    void transportEndRejectsEveryNonBooleanJsonType() {
        var legacy = new String(payload(reading(1, NOW)), StandardCharsets.UTF_8);
        for (String value : List.of("\"true\"", "1", "null", "[]", "{}")) {
            var invalid = legacy.substring(0, legacy.length() - 1) + ",\"transportEnd\":" + value + "}";
            assertThat(send(invalid.getBytes(StandardCharsets.UTF_8))).isEqualTo(IngestOutcome.MALFORMED);
        }
        assertThat(kafka.events).isEmpty();
        var explicitFalse = new TelemetryReading(DEVICE, "BATCH-00000", 1, NOW, 4.2, 88.5, 23.1, 113.2, 95.0,
                false);
        assertThat(send(payload(explicitFalse))).isEqualTo(IngestOutcome.ACCEPTED);
        assertThat(kafka.events).singleElement().satisfies(event -> assertThat(event.reading().transportEnd()).isFalse());
    }

    @Test
    void redeliveredMessageIsNotForwardedTwice() {
        var payload = payload(reading(1, NOW));

        assertThat(send(payload)).isEqualTo(IngestOutcome.ACCEPTED);
        assertThat(send(payload)).isEqualTo(IngestOutcome.DUPLICATE);
        assertThat(send(payload)).isEqualTo(IngestOutcome.DUPLICATE);

        assertThat(kafka.events).hasSize(1);
        assertThat(count(IngestOutcome.DUPLICATE)).isEqualTo(2);
    }

    @Test
    void sameSequenceWithDifferentContentIsStillADuplicate() {
        assertThat(send(payload(reading(5, NOW)))).isEqualTo(IngestOutcome.ACCEPTED);
        var resent = new TelemetryReading(DEVICE, "BATCH-00000", 5, NOW.plusSeconds(1), 9.9, 50, 23, 113, 90);

        assertThat(send(payload(resent))).isEqualTo(IngestOutcome.DUPLICATE);
        assertThat(kafka.events).hasSize(1);
    }

    @Test
    void differentSequencesAreAllForwarded() {
        for (long seq = 1; seq <= 5; seq++) {
            assertThat(send(payload(reading(seq, NOW)))).isEqualTo(IngestOutcome.ACCEPTED);
        }
        assertThat(kafka.events).extracting(TelemetryEvent::eventId)
                .containsExactly("DEV-000001:1", "DEV-000001:2", "DEV-000001:3", "DEV-000001:4", "DEV-000001:5");
    }

    @Test
    void failedKafkaWriteReleasesTheKeySoTheRetrySucceeds() {
        var payload = payload(reading(1, NOW));
        kafka.failNext = true;

        assertThatThrownBy(() -> send(payload)).isInstanceOf(IllegalStateException.class);
        assertThat(kafka.events).isEmpty();

        assertThat(send(payload)).isEqualTo(IngestOutcome.ACCEPTED);
        assertThat(kafka.events).hasSize(1);
    }

    @Test
    void crashBeforeCompletingIsRetriedAfterTheProcessingClaimExpires() {
        var payload = payload(reading(1, NOW));
        var guard = new IdempotencyGuard(new InMemoryIdempotencyStore(clock), "idem:iot-ingest:");
        // Another instance claimed the key and died before writing to Kafka.
        guard.begin("dev:DEV-000001:1", properties.processingTtl());
        processor = new TelemetryProcessor(properties, keys, guard, kafka, json, clock, meters);

        var busy = send(payload);
        assertThat(busy).isEqualTo(IngestOutcome.IN_PROGRESS);
        assertThat(busy.result()).as("must not be acknowledged").isEqualTo(IngestOutcome.Result.RETRY);
        clock.advance(properties.processingTtl().plusSeconds(1));
        assertThat(send(payload)).isEqualTo(IngestOutcome.ACCEPTED);
        assertThat(kafka.events).hasSize(1);
    }

    @Test
    void aSlowKafkaWriteThatOutlivesItsClaimIsCounted() {
        var payload = payload(reading(1, NOW));
        kafka.onPublish = () -> clock.advance(properties.processingTtl().plusSeconds(1));

        assertThat(send(payload)).isEqualTo(IngestOutcome.ACCEPTED);

        assertThat(meters.get("iot.ingest.claims.lost").counter().count()).isEqualTo(1);
    }

    @Test
    void claimMustOutlastTheKafkaConfirmationWait() {
        assertThatThrownBy(() -> new IotIngestProperties("dev", Duration.ofHours(24), Duration.ofMinutes(5),
                Duration.ofSeconds(15), 4096, 3, Duration.ofSeconds(10), properties.mqtt()))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("processing-ttl");
    }

    @Test
    void environmentsSharingOneRedisDoNotSeeEachOthersKeys() {
        var store = new InMemoryIdempotencyStore(clock);
        var ci = new IotIngestProperties("ci-1", properties.dedupeWindow(), properties.maxClockSkew(),
                properties.processingTtl(), properties.maxPayloadBytes(), 3, properties.kafkaSendTimeout(), properties.mqtt());
        var devProcessor = new TelemetryProcessor(properties, keys, new IdempotencyGuard(store, "idem:iot-ingest:"),
                kafka, json, clock, meters);
        var ciProcessor = new TelemetryProcessor(ci, keys, new IdempotencyGuard(store, "idem:iot-ingest:"),
                kafka, json, clock, new SimpleMeterRegistry());
        var payload = payload(reading(1, NOW));
        var signature = DeviceSignatures.sign(device.getPrivate(), payload);

        assertThat(ciProcessor.process(IotTopics.telemetry("ci-1", DEVICE), payload, signature)).isEqualTo(IngestOutcome.ACCEPTED);
        assertThat(devProcessor.process(IotTopics.telemetry("dev", DEVICE), payload, signature)).isEqualTo(IngestOutcome.ACCEPTED);
        assertThat(devProcessor.process(IotTopics.telemetry("dev", DEVICE), payload, signature)).isEqualTo(IngestOutcome.DUPLICATE);
        assertThat(kafka.events).hasSize(2);
    }

    @Test
    void badSignaturesAreRejectedAndCounted() {
        var payload = payload(reading(1, NOW));
        var other = DeviceSignatures.generateKeyPair();
        var topic = IotTopics.telemetry("dev", DEVICE);

        assertThat(processor.process(topic, payload, DeviceSignatures.sign(other.getPrivate(), payload)))
                .isEqualTo(IngestOutcome.BAD_SIGNATURE);
        assertThat(processor.process(topic, payload, null)).isEqualTo(IngestOutcome.BAD_SIGNATURE);
        assertThat(processor.process(topic, payload, "garbage")).isEqualTo(IngestOutcome.BAD_SIGNATURE);
        var tampered = new String(payload, StandardCharsets.UTF_8).replace("4.2", "4.3").getBytes(StandardCharsets.UTF_8);
        assertThat(processor.process(topic, tampered, DeviceSignatures.sign(device.getPrivate(), payload)))
                .isEqualTo(IngestOutcome.BAD_SIGNATURE);

        assertThat(kafka.events).isEmpty();
        assertThat(count(IngestOutcome.BAD_SIGNATURE)).isEqualTo(4);
        assertThat(meters.get("iot.ingest.messages").tag("result", "rejected").counters().stream()
                .mapToDouble(c -> c.count()).sum()).isEqualTo(4);
    }

    @Test
    void unknownDeviceIsRejected() {
        var stranger = new TelemetryReading("DEV-999999", "B", 1, NOW, 4, 80, 23, 113, 90);
        var payload = payload(stranger);

        var outcome = processor.process(IotTopics.telemetry("dev", "DEV-999999"), payload,
                DeviceSignatures.sign(device.getPrivate(), payload));

        assertThat(outcome).isEqualTo(IngestOutcome.UNKNOWN_DEVICE);
        assertThat(kafka.events).isEmpty();
    }

    @Test
    void aDeviceCannotWriteForAnotherDevice() {
        // Validly signed by DEV-000001, but the body claims DEV-000002.
        var spoofed = new TelemetryReading("DEV-000002", "B", 1, NOW, 4, 80, 23, 113, 90);

        assertThat(send(payload(spoofed))).isEqualTo(IngestOutcome.TOPIC_MISMATCH);
        assertThat(kafka.events).isEmpty();
    }

    @Test
    void topicsOutsideThisEnvironmentAreRejected() {
        var payload = payload(reading(1, NOW));
        var signature = DeviceSignatures.sign(device.getPrivate(), payload);

        assertThat(processor.process(IotTopics.telemetry("prod", DEVICE), payload, signature))
                .isEqualTo(IngestOutcome.TOPIC_MISMATCH);
        assertThat(processor.process("trustscf/dev/devices/" + DEVICE + "/other", payload, signature))
                .isEqualTo(IngestOutcome.TOPIC_MISMATCH);
    }

    @Test
    void malformedButSignedPayloadsAreRejected() {
        assertThat(send("not json".getBytes(StandardCharsets.UTF_8))).isEqualTo(IngestOutcome.MALFORMED);
        assertThat(send("{\"deviceId\":\"DEV-000001\",\"seq\":1}".getBytes(StandardCharsets.UTF_8)))
                .as("missing ts").isEqualTo(IngestOutcome.MALFORMED);
        assertThat(send("null".getBytes(StandardCharsets.UTF_8))).as("signed JSON null").isEqualTo(IngestOutcome.MALFORMED);
        assertThat(send(payload(reading(0, NOW)))).as("seq must start at 1").isEqualTo(IngestOutcome.MALFORMED);
        assertThat(send(payload(reading(-3, NOW)))).isEqualTo(IngestOutcome.MALFORMED);
        assertThat(kafka.events).isEmpty();
    }

    @Test
    void oversizedPayloadIsRejectedBeforeAnyWork() {
        var huge = new byte[properties.maxPayloadBytes() + 1];

        assertThat(processor.process(IotTopics.telemetry("dev", DEVICE), huge, "x")).isEqualTo(IngestOutcome.TOO_LARGE);
        assertThat(keys.lookups).isZero();
    }

    @Test
    void readingsOutsideTheTimeWindowAreRejected() {
        var window = properties.dedupeWindow();

        assertThat(send(payload(reading(1, NOW.minus(window).minusSeconds(1))))).isEqualTo(IngestOutcome.STALE);
        assertThat(send(payload(reading(2, NOW.plus(properties.maxClockSkew()).plusSeconds(1)))))
                .isEqualTo(IngestOutcome.FUTURE);
        assertThat(send(payload(reading(3, NOW.minus(window).plusSeconds(1))))).isEqualTo(IngestOutcome.ACCEPTED);
        assertThat(send(payload(reading(4, NOW.plus(properties.maxClockSkew()))))).isEqualTo(IngestOutcome.ACCEPTED);
    }

    @Test
    void duplicateIsStillCaughtAtTheEndOfTheWindow() {
        var payload = payload(reading(1, NOW));
        assertThat(send(payload)).isEqualTo(IngestOutcome.ACCEPTED);

        clock.advance(properties.dedupeWindow().minusSeconds(1));
        assertThat(send(payload)).isEqualTo(IngestOutcome.DUPLICATE);
        clock.advance(Duration.ofSeconds(2));
        assertThat(send(payload)).as("too old now: rejected, not re-accepted").isEqualTo(IngestOutcome.STALE);
        assertThat(kafka.events).hasSize(1);
    }

    static final class FakeKeys implements DeviceKeyRegistry {
        private final Map<String, PublicKey> keys = new HashMap<>();
        int lookups;

        void put(String deviceId, PublicKey key) {
            keys.put(deviceId, key);
        }

        @Override
        public Registration register(String deviceId, String publicKeyBase64) {
            throw new UnsupportedOperationException();
        }

        @Override
        public PublicKey find(String deviceId) {
            lookups++;
            return keys.get(deviceId);
        }
    }

    static final class RecordingPublisher implements TelemetryPublisher {
        final List<TelemetryEvent> events = new ArrayList<>();
        boolean failNext;
        Runnable onPublish = () -> { };

        @Override
        public void publish(TelemetryEvent event) {
            onPublish.run();
            if (failNext) {
                failNext = false;
                throw new IllegalStateException("Kafka down");
            }
            events.add(event);
        }
    }

    static final class MutableClock extends Clock {
        private Instant now;

        MutableClock(Instant now) {
            this.now = now;
        }

        void advance(Duration duration) {
            now = now.plus(duration);
        }

        @Override
        public java.time.ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
