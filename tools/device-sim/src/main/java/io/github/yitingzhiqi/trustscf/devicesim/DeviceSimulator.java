package io.github.yitingzhiqi.trustscf.devicesim;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.hivemq.client.mqtt.MqttClient;
import com.hivemq.client.mqtt.datatypes.MqttQos;
import com.hivemq.client.mqtt.mqtt5.Mqtt5AsyncClient;
import io.github.yitingzhiqi.trustscf.iot.api.DeviceSignatures;
import io.github.yitingzhiqi.trustscf.iot.api.IotTopics;
import io.github.yitingzhiqi.trustscf.iot.api.TelemetryReading;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import tools.jackson.databind.json.JsonMapper;

/**
 * Simulated cold-chain devices. Each device has its own MQTT connection (client id = device id),
 * its own Ed25519 key, and publishes one signed reading per {@code --interval} with QoS 1. The
 * signature goes into the MQTT 5 user property {@code sig}, computed over the exact payload bytes.
 */
public final class DeviceSimulator implements AutoCloseable {

    /** Counts of one run, for the summary line and for tests. */
    public record Summary(long published, long failed) {
    }

    private final SimulatorConfig config;
    private final DeviceStateStore state;
    static final JsonMapper JSON = JsonMapper.builder().withConfigOverride(TelemetryReading.class, config ->
            config.setInclude(JsonInclude.Value.construct(JsonInclude.Include.NON_NULL,
                    JsonInclude.Include.USE_DEFAULTS))).build();
    private final Clock clock;
    private final List<SimulatedDevice> devices = new ArrayList<>();
    private final AtomicLong published = new AtomicLong();
    private final AtomicLong failed = new AtomicLong();

    private record SimulatedDevice(String id, String topic, DeviceStateStore.DeviceKeys keys,
            ReadingGenerator generator, Mqtt5AsyncClient client, AtomicLong nextSeq) {
    }

    public DeviceSimulator(SimulatorConfig config, Clock clock) throws IOException {
        this.config = config;
        this.clock = clock;
        this.state = new DeviceStateStore(config.stateFile());
    }

    public static void main(String[] args) throws Exception {
        if (args.length > 0 && ("--help".equals(args[0]) || "-h".equals(args[0]))) {
            System.out.print(SimulatorConfig.USAGE);
            return;
        }
        SimulatorConfig config;
        try {
            config = SimulatorConfig.parse(args);
        } catch (IllegalArgumentException e) {
            System.err.println(e.getMessage());
            System.err.print(SimulatorConfig.USAGE);
            System.exit(2);
            return;
        }
        try (var simulator = new DeviceSimulator(config, Clock.systemUTC())) {
            Runtime.getRuntime().addShutdownHook(new Thread(simulator::saveQuietly));
            simulator.start();
            var summary = simulator.run();
            System.out.printf("device-sim: published=%d failed=%d devices=%d%n",
                    summary.published(), summary.failed(), config.devices());
        }
    }

    /** Loads or creates keys, registers them with iot-ingest, connects every device. */
    public void start() throws IOException, InterruptedException {
        for (int i = 0; i < config.devices(); i++) {
            var id = config.deviceId(i);
            var keys = state.keysFor(id);
            var client = MqttClient.builder().useMqttVersion5()
                    // Client ids are broker-wide: prefix the env so dev and CI simulators never kick each other off.
                    .identifier(config.env() + "-" + id)
                    .serverHost(config.mqttHost())
                    .serverPort(config.mqttPort())
                    .automaticReconnectWithDefaultConfig()
                    .buildAsync();
            devices.add(new SimulatedDevice(id, IotTopics.telemetry(config.env(), id), keys,
                    new ReadingGenerator(id, config.batchId(i), config.seed(), i), client,
                    new AtomicLong(state.nextSeq(id))));
        }
        state.save();
        if (config.ingestUrl() != null) {
            registerKeys();
        }
        CompletableFuture.allOf(devices.stream()
                .map(d -> d.client().connectWith().cleanStart(true).send())
                .toArray(CompletableFuture[]::new)).join();
    }

    private void registerKeys() throws IOException, InterruptedException {
        try (var http = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY)
                .connectTimeout(Duration.ofSeconds(5)).build()) {
            for (var device : devices) {
                var uri = URI.create(config.ingestUrl() + "/api/iot/devices/" + device.id() + "/public-key");
                var body = JSON.writeValueAsString(
                        java.util.Map.of("publicKey", DeviceSignatures.encodePublicKey(device.keys().publicKey())));
                var response = http.send(HttpRequest.newBuilder(uri)
                        .header("Content-Type", "application/json")
                        .PUT(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() != 200 && response.statusCode() != 201) {
                    throw new IOException("Registering " + device.id() + " failed: HTTP " + response.statusCode()
                            + " " + response.body());
                }
            }
        }
    }

    /** Publishes {@code readings} rounds (or forever), one round per interval; waits for every PUBACK. */
    public Summary run() throws InterruptedException {
        long round = 0;
        long nextAt = System.nanoTime();
        while (config.readings() == 0 || round < config.readings()) {
            publishRound(config.endsTransportOnRound(round + 1));
            round++;
            nextAt += config.interval().toNanos();
            long sleep = nextAt - System.nanoTime();
            if (sleep > 0 && (config.readings() == 0 || round < config.readings())) {
                TimeUnit.NANOSECONDS.sleep(sleep);
            }
        }
        saveQuietly();
        return new Summary(published.get(), failed.get());
    }

    /**
     * One reading per device; returns when the broker acknowledged (PUBACK) all of them. The
     * sequence numbers are reserved and saved <em>before</em> publishing, so an interrupted run can
     * skip numbers but never reuse one that may already have reached iot-ingest.
     */
    private void publishRound(boolean transportEnd) {
        var readings = new ArrayList<TelemetryReading>(devices.size());
        for (var device : devices) {
            long seq = device.nextSeq().getAndIncrement();
            readings.add(device.generator().next(seq, clock.instant(), transportEnd));
            state.setNextSeq(device.id(), device.nextSeq().get());
        }
        try {
            state.save();
        } catch (IOException e) {
            throw new UncheckedIOException("Could not reserve sequence numbers in " + config.stateFile(), e);
        }
        var futures = new ArrayList<CompletableFuture<?>>();
        for (int i = 0; i < devices.size(); i++) {
            futures.add(publish(devices.get(i), readings.get(i)));
        }
        CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new)).exceptionally(e -> null).join();
    }

    private CompletableFuture<?> publish(SimulatedDevice device, TelemetryReading reading) {
        byte[] payload = JSON.writeValueAsBytes(reading);
        var signature = DeviceSignatures.sign(device.keys().privateKey(), payload);
        return device.client().publishWith()
                .topic(device.topic())
                .qos(MqttQos.AT_LEAST_ONCE)
                .payload(payload)
                .contentType("application/json")
                .userProperties().add(TelemetryReading.SIGNATURE_PROPERTY, signature).applyUserProperties()
                .send()
                .whenComplete((result, error) -> {
                    if (error == null && result.getError().isEmpty()) {
                        published.incrementAndGet();
                    } else {
                        failed.incrementAndGet();
                    }
                });
    }

    private void saveQuietly() {
        try {
            state.save();
        } catch (IOException e) {
            System.err.println("device-sim: could not save state: " + e.getMessage());
        }
    }

    @Override
    public void close() {
        CompletableFuture.allOf(devices.stream()
                .filter(d -> d.client().getState().isConnected())
                .map(d -> d.client().disconnect())
                .toArray(CompletableFuture[]::new)).exceptionally(e -> null).join();
    }
}
