package io.github.yitingzhiqi.trustscf.devicesim;

import static org.assertj.core.api.Assertions.assertThat;

import com.hivemq.client.mqtt.MqttClient;
import com.hivemq.client.mqtt.datatypes.MqttQos;
import com.hivemq.client.mqtt.mqtt5.message.publish.Mqtt5Publish;
import io.github.yitingzhiqi.trustscf.iot.api.DeviceSignatures;
import io.github.yitingzhiqi.trustscf.iot.api.IotTopics;
import io.github.yitingzhiqi.trustscf.iot.api.TelemetryReading;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.json.JsonMapper;

/** The simulator against a real EMQX 5.10: every reading arrives, signed, with continuing sequence numbers. */
@Testcontainers
class DeviceSimulatorIT {

    @Container
    static final GenericContainer<?> EMQX = new GenericContainer<>(DockerImageName.parse("emqx/emqx:5.10.6"))
            .withExposedPorts(1883)
            .waitingFor(Wait.forLogMessage(".*is running now.*", 1));

    @TempDir
    Path dir;

    private final JsonMapper json = JsonMapper.builder().build();

    private SimulatorConfig config(int devices, int readings) {
        return SimulatorConfig.parse(new String[] {"--devices", String.valueOf(devices), "--readings",
                String.valueOf(readings), "--interval", "50ms", "--devices-per-batch", "2", "--env", "simit",
                "--mqtt-host", EMQX.getHost(), "--mqtt-port", String.valueOf(EMQX.getMappedPort(1883)),
                "--ingest-url", "none", "--state-file", dir.resolve("state.properties").toString()});
    }

    @Test
    void everyReadingArrivesSignedAndTheSequenceContinuesAcrossRuns() throws Exception {
        var received = new CopyOnWriteArrayList<Mqtt5Publish>();
        var listener = MqttClient.builder().useMqttVersion5().identifier("sim-it-" + UUID.randomUUID())
                .serverHost(EMQX.getHost()).serverPort(EMQX.getMappedPort(1883)).buildAsync();
        listener.connect().join();
        listener.subscribeWith().topicFilter(IotTopics.telemetryFilter("simit")).qos(MqttQos.AT_LEAST_ONCE)
                .callback(received::add).send().join();

        DeviceSimulator.Summary first;
        try (var simulator = new DeviceSimulator(config(3, 4), Clock.systemUTC())) {
            simulator.start();
            first = simulator.run();
        }
        // Sequence numbers were reserved on disk before each round was sent.
        assertThat(new DeviceStateStore(dir.resolve("state.properties")).nextSeq("DEV-000000")).isEqualTo(5);
        DeviceSimulator.Summary second;
        try (var simulator = new DeviceSimulator(config(3, 2), Clock.systemUTC())) {
            simulator.start();
            second = simulator.run();
        }
        awaitSize(received, 18);
        listener.disconnect().join();

        assertThat(first).isEqualTo(new DeviceSimulator.Summary(12, 0));
        assertThat(second).isEqualTo(new DeviceSimulator.Summary(6, 0));
        assertThat(received).hasSize(18);
        var state = new DeviceStateStore(dir.resolve("state.properties"));
        for (var publish : received) {
            var reading = json.readValue(publish.getPayloadAsBytes(), TelemetryReading.class);
            assertThat(publish.getQos()).isEqualTo(MqttQos.AT_LEAST_ONCE);
            assertThat(publish.getTopic().toString()).isEqualTo(IotTopics.telemetry("simit", reading.deviceId()));
            var signature = publish.getUserProperties().asList().stream()
                    .filter(p -> p.getName().toString().equals(TelemetryReading.SIGNATURE_PROPERTY))
                    .map(p -> p.getValue().toString()).findFirst().orElseThrow();
            assertThat(DeviceSignatures.verify(state.keysFor(reading.deviceId()).publicKey(),
                    publish.getPayloadAsBytes(), signature)).isTrue();
        }
        var ids = received.stream().map(p -> json.readValue(p.getPayloadAsBytes(), TelemetryReading.class))
                .map(r -> r.eventId() + "@" + r.batchId()).toList();
        assertThat(ids).doesNotHaveDuplicates().containsAll(List.of(
                "DEV-000000:1@BATCH-00000", "DEV-000000:6@BATCH-00000", "DEV-000002:6@BATCH-00001"));
        assertThat(state.nextSeq("DEV-000001")).isEqualTo(7);
    }

    @Test
    void simulatorsOfDifferentEnvironmentsWithTheSameDeviceIdsDoNotKickEachOtherOff() throws Exception {
        var other = SimulatorConfig.parse(new String[] {"--devices", "1", "--readings", "3", "--interval", "50ms",
                "--env", "otherenv", "--mqtt-host", EMQX.getHost(), "--mqtt-port", String.valueOf(EMQX.getMappedPort(1883)),
                "--ingest-url", "none", "--state-file", dir.resolve("other.properties").toString()});
        try (var a = new DeviceSimulator(config(1, 3), Clock.systemUTC());
                var b = new DeviceSimulator(other, Clock.systemUTC())) {
            a.start();
            b.start();
            assertThat(a.run()).isEqualTo(new DeviceSimulator.Summary(3, 0));
            assertThat(b.run()).isEqualTo(new DeviceSimulator.Summary(3, 0));
        }
    }

    private static void awaitSize(List<?> list, int size) throws InterruptedException {
        var deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (list.size() < size && System.nanoTime() < deadline) {
            TimeUnit.MILLISECONDS.sleep(50);
        }
    }
}
