package io.github.yitingzhiqi.trustscf.iot.ingest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.hivemq.client.mqtt.mqtt5.Mqtt5BlockingClient.Mqtt5Publishes;
import com.hivemq.client.mqtt.mqtt5.message.publish.Mqtt5Publish;
import io.github.yitingzhiqi.trustscf.iot.api.IotTopics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class MqttTelemetrySubscriberTest {

    @Test
    void oneDeviceKeepsItsReceiveOrder() throws Exception {
        for (int workers : List.of(1, 8)) {
            try (var fixture = new Fixture(workers, 4)) {
                for (int seq : List.of(3, 1, 2)) {
                    fixture.enqueue("DEV-A", seq);
                }
                fixture.subscriber.startReceiving(fixture.stream);

                assertThat(fixture.takeAcks(3)).containsExactly(3, 1, 2);
                assertThat(fixture.processed).containsExactly(3, 1, 2);
            }
        }
    }

    @Test
    void anotherLaneCanProcessWhileOneLaneIsBlocked() throws Exception {
        try (var fixture = new Fixture(8, 4)) {
            assertThat(laneOf("DEV-A", 8)).isNotEqualTo(laneOf("DEV-B", 8));
            var blocked = new CountDownLatch(1);
            var resume = new CountDownLatch(1);
            fixture.pauseProcessing(1, blocked, resume);
            fixture.enqueue("DEV-A", 1);
            fixture.enqueue("DEV-A", 2);
            fixture.enqueue("DEV-B", 3);

            fixture.subscriber.startReceiving(fixture.stream);

            assertThat(blocked.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(fixture.takeAcks(1)).containsExactly(3);
            assertThat(fixture.acks).isEmpty();
            resume.countDown();
            assertThat(fixture.takeAcks(2)).containsExactly(1, 2);
        }
    }

    @Test
    void aFullLaneBlocksTheReceiverAndKeepsEveryMessage() throws Exception {
        try (var fixture = new Fixture(8, 1)) {
            var blocked = new CountDownLatch(1);
            var resume = new CountDownLatch(1);
            var thirdReceived = new CountDownLatch(1);
            var fourthReceived = new CountDownLatch(1);
            fixture.pauseProcessing(1, blocked, resume);
            when(fixture.stream.receive(anyLong(), any(TimeUnit.class))).thenAnswer(call -> {
                var next = fixture.incoming.poll(call.getArgument(0, Long.class), call.getArgument(1, TimeUnit.class));
                if (next != null && sequence(next) == 3) {
                    thirdReceived.countDown();
                }
                if (next != null && sequence(next) == 4) {
                    fourthReceived.countDown();
                }
                return Optional.ofNullable(next);
            });
            for (int seq : List.of(1, 2, 3, 4)) {
                fixture.enqueue("DEV-A", seq);
            }
            fixture.subscriber.startReceiving(fixture.stream);

            assertThat(blocked.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(thirdReceived.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(fixture.meters.get("iot.ingest.lane.queue").tag("lane", Integer.toString(laneOf("DEV-A", 8)))
                    .gauge().value()).isEqualTo(1);
            assertThat(fourthReceived.await(200, TimeUnit.MILLISECONDS)).isFalse();

            resume.countDown();
            assertThat(fourthReceived.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(fixture.takeAcks(4)).containsExactly(1, 2, 3, 4);
        }
    }

    @Test
    void validatesWorkerAndCapacityBounds() {
        for (int workers : List.of(0, -1, 65)) {
            assertThatThrownBy(() -> mqtt(workers, 256)).isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("mqtt.workers");
        }
        for (int capacity : List.of(0, -1)) {
            assertThatThrownBy(() -> mqtt(8, capacity)).isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("mqtt.lane-capacity");
        }
        assertThat(mqtt(1, 1).workers()).isEqualTo(1);
        assertThat(mqtt(64, 256).workers()).isEqualTo(64);
    }

    private static int sequence(Mqtt5Publish publish) {
        return publish.getPayloadAsBytes()[0];
    }

    private static int laneOf(String deviceId, int workers) {
        return Math.floorMod(deviceId.hashCode(), workers);
    }

    private static IotIngestProperties.Mqtt mqtt(int workers, int capacity) {
        return new IotIngestProperties.Mqtt(false, "localhost", 1883, "test", "iot-ingest",
                null, null, Duration.ofHours(1), workers, capacity);
    }

    private static final class Fixture implements AutoCloseable {
        final SimpleMeterRegistry meters = new SimpleMeterRegistry();
        final BlockingQueue<Mqtt5Publish> incoming = new LinkedBlockingQueue<>();
        final BlockingQueue<Integer> processed = new LinkedBlockingQueue<>();
        final BlockingQueue<Integer> acks = new LinkedBlockingQueue<>();
        final TelemetryProcessor processor = mock();
        final Mqtt5Publishes stream = mock();
        final MqttTelemetrySubscriber subscriber;

        Fixture(int workers, int capacity) throws InterruptedException {
            var properties = new IotIngestProperties("dev", Duration.ofHours(24), Duration.ofMinutes(5),
                    Duration.ofSeconds(30), 4096, 3, Duration.ofSeconds(10), mqtt(workers, capacity));
            subscriber = new MqttTelemetrySubscriber(properties, processor, meters) {
                @Override
                void acknowledge(Mqtt5Publish publish) {
                    acks.add(sequence(publish));
                }
            };
            when(stream.receive(anyLong(), any(TimeUnit.class))).thenAnswer(call ->
                    Optional.ofNullable(incoming.poll(call.getArgument(0, Long.class), call.getArgument(1, TimeUnit.class))));
            when(processor.process(anyString(), any(byte[].class), nullable(String.class))).thenAnswer(call -> {
                processed.add((int) call.getArgument(1, byte[].class)[0]);
                return IngestOutcome.ACCEPTED;
            });
        }

        void enqueue(String deviceId, int seq) {
            incoming.add(Mqtt5Publish.builder().topic(IotTopics.telemetry("dev", deviceId))
                    .payload(new byte[] {(byte) seq}).build());
        }

        void pauseProcessing(int seq, CountDownLatch entered, CountDownLatch resume) {
            when(processor.process(anyString(), any(byte[].class), nullable(String.class))).thenAnswer(call -> {
                if (call.getArgument(1, byte[].class)[0] == seq) {
                    entered.countDown();
                    try {
                        if (!resume.await(10, TimeUnit.SECONDS)) {
                            throw new AssertionError("Timed out waiting to resume telemetry processing");
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return IngestOutcome.IN_PROGRESS;
                    }
                }
                return IngestOutcome.ACCEPTED;
            });
        }

        List<Integer> takeAcks(int count) throws InterruptedException {
            var observed = new ArrayList<Integer>(count);
            for (int i = 0; i < count; i++) {
                var ack = acks.poll(5, TimeUnit.SECONDS);
                assertThat(ack).as("acknowledgement %s", i + 1).isNotNull();
                observed.add(ack);
            }
            return observed;
        }

        @Override
        public void close() {
            subscriber.stop();
            meters.close();
        }
    }
}
