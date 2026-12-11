package io.github.yitingzhiqi.trustscf.devicesim;

import io.github.yitingzhiqi.trustscf.iot.api.IotTopics;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * Command-line options. Every value has a default so {@code java -jar device-sim.jar} alone
 * sends 5 devices x 10 readings to localhost.
 *
 * @param devices         number of simulated devices
 * @param interval        time between two readings of one device (the frequency)
 * @param readings        readings per device; 0 means run until stopped
 * @param transportEnd    marks the last reading for each device
 * @param devicesPerBatch devices that travel in one shipment batch
 * @param batchPrefix     batch ids are {@code <batchPrefix>-00000}, {@code -00001}, ...
 * @param devicePrefix    device ids are {@code <devicePrefix>-000000}, ...
 * @param seed            makes the generated values reproducible (timestamps are real time)
 * @param env             environment prefix of the MQTT topics
 * @param mqttHost        EMQX host
 * @param mqttPort        EMQX MQTT port
 * @param ingestUrl       iot-ingest base URL used to register public keys; null skips registration
 * @param stateFile       private keys and next sequence numbers, kept between runs
 */
public record SimulatorConfig(
        int devices,
        Duration interval,
        long readings,
        boolean transportEnd,
        int devicesPerBatch,
        String batchPrefix,
        String devicePrefix,
        long seed,
        String env,
        String mqttHost,
        int mqttPort,
        URI ingestUrl,
        Path stateFile) {

    public static final String USAGE = """
            Usage: java -jar device-sim.jar [options]   (all data is synthetic)
              --devices N            number of devices (default 5)
              --interval DURATION    time between readings of one device, e.g. 1s, 500ms (default 1s)
              --readings N           readings per device, 0 = until stopped (default 10)
              --transport-end        mark each last reading; requires positive --readings
              --devices-per-batch N  devices per shipment batch (default 20)
              --batch-prefix S       batch id prefix (default BATCH)
              --device-prefix S      device id prefix (default DEV)
              --seed N               seed for reproducible values (default 42)
              --env S                topic environment prefix (default dev)
              --mqtt-host H          EMQX host (default localhost)
              --mqtt-port P          EMQX MQTT port (default 1883)
              --ingest-url URL       iot-ingest base URL for key registration (default http://localhost:8080,
                                     'none' to skip)
              --state-file PATH      keys and sequence numbers (default device-sim-state.properties)
            """;

    public SimulatorConfig {
        require(devices > 0 && devices <= 1_000_000, "--devices must be 1..1000000");
        require(!interval.isNegative() && !interval.isZero(), "--interval must be positive");
        require(readings >= 0, "--readings must be >= 0");
        require(!transportEnd || readings > 0, "--transport-end requires --readings > 0");
        require(devicesPerBatch > 0, "--devices-per-batch must be positive");
        require(IotTopics.isValidId(batchPrefix + "-00000"), "--batch-prefix: letters, digits, '-', '_' only");
        require(IotTopics.isValidId(devicePrefix + "-000000"), "--device-prefix: letters, digits, '-', '_' only");
        require(IotTopics.isValidId(env), "--env: letters, digits, '-', '_' only");
        require(mqttPort > 0 && mqttPort < 65536, "--mqtt-port must be 1..65535");
    }

    public static SimulatorConfig defaults() {
        return parse(new String[0]);
    }

    public static SimulatorConfig parse(String[] args) {
        int devices = 5;
        Duration interval = Duration.ofSeconds(1);
        long readings = 10;
        boolean transportEnd = false;
        int devicesPerBatch = 20;
        String batchPrefix = "BATCH";
        String devicePrefix = "DEV";
        long seed = 42;
        String env = "dev";
        String mqttHost = "localhost";
        int mqttPort = 1883;
        URI ingestUrl = URI.create("http://localhost:8080");
        Path stateFile = Path.of("device-sim-state.properties");

        var rest = new ArrayList<>(List.of(args));
        while (!rest.isEmpty()) {
            var name = rest.removeFirst();
            if ("--transport-end".equals(name)) {
                transportEnd = true;
                continue;
            }
            require(!rest.isEmpty(), "Missing value for " + name);
            var value = rest.removeFirst();
            try {
                switch (name) {
                    case "--devices" -> devices = Integer.parseInt(value);
                    case "--interval" -> interval = parseDuration(value);
                    case "--readings" -> readings = Long.parseLong(value);
                    case "--devices-per-batch" -> devicesPerBatch = Integer.parseInt(value);
                    case "--batch-prefix" -> batchPrefix = value;
                    case "--device-prefix" -> devicePrefix = value;
                    case "--seed" -> seed = Long.parseLong(value);
                    case "--env" -> env = value;
                    case "--mqtt-host" -> mqttHost = value;
                    case "--mqtt-port" -> mqttPort = Integer.parseInt(value);
                    case "--ingest-url" -> ingestUrl = "none".equals(value) ? null : URI.create(value);
                    case "--state-file" -> stateFile = Path.of(value);
                    default -> throw new IllegalArgumentException("Unknown option " + name);
                }
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("Not a number for " + name + ": " + value, e);
            }
        }
        return new SimulatorConfig(devices, interval, readings, transportEnd, devicesPerBatch, batchPrefix, devicePrefix, seed, env,
                mqttHost, mqttPort, ingestUrl, stateFile);
    }

    /** {@code 500ms}, {@code 2s}, {@code 1m}, or ISO-8601 such as {@code PT0.5S}. */
    static Duration parseDuration(String value) {
        if (value.endsWith("ms")) {
            return Duration.ofMillis(Long.parseLong(value.substring(0, value.length() - 2)));
        }
        if (value.endsWith("s")) {
            return Duration.ofSeconds(Long.parseLong(value.substring(0, value.length() - 1)));
        }
        if (value.endsWith("m")) {
            return Duration.ofMinutes(Long.parseLong(value.substring(0, value.length() - 1)));
        }
        return Duration.parse(value);
    }

    boolean endsTransportOnRound(long round) {
        return transportEnd && round == readings;
    }

    public String deviceId(int index) {
        return "%s-%06d".formatted(devicePrefix, index);
    }

    public String batchId(int index) {
        return "%s-%05d".formatted(batchPrefix, index / devicesPerBatch);
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new IllegalArgumentException(message);
        }
    }
}
