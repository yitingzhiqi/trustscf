package io.github.yitingzhiqi.trustscf.devicesim;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.time.Duration;
import org.junit.jupiter.api.Test;

class SimulatorConfigTest {

    @Test
    void defaultsSendAFewReadingsToLocalhost() {
        var config = SimulatorConfig.defaults();

        assertThat(config.devices()).isEqualTo(5);
        assertThat(config.interval()).isEqualTo(Duration.ofSeconds(1));
        assertThat(config.readings()).isEqualTo(10);
        assertThat(config.env()).isEqualTo("dev");
        assertThat(config.ingestUrl()).hasToString("http://localhost:8080");
    }

    @Test
    void devicesFrequencyAndBatchesAreConfigurable() {
        var config = SimulatorConfig.parse(new String[] {"--devices", "50", "--interval", "250ms", "--readings", "0",
                "--devices-per-batch", "10", "--batch-prefix", "SHIP", "--device-prefix", "TRUCK", "--env", "ci-3",
                "--mqtt-host", "emqx", "--mqtt-port", "11883", "--ingest-url", "none", "--state-file", "/tmp/s.properties",
                "--seed", "7"});

        assertThat(config.devices()).isEqualTo(50);
        assertThat(config.interval()).isEqualTo(Duration.ofMillis(250));
        assertThat(config.readings()).isZero();
        assertThat(config.ingestUrl()).isNull();
        assertThat(config.stateFile()).isEqualTo(Path.of("/tmp/s.properties"));
        assertThat(config.deviceId(7)).isEqualTo("TRUCK-000007");
        assertThat(config.batchId(9)).isEqualTo("SHIP-00000");
        assertThat(config.batchId(10)).isEqualTo("SHIP-00001");
    }

    @Test
    void durationsAcceptShortAndIsoForms() {
        assertThat(SimulatorConfig.parseDuration("2s")).isEqualTo(Duration.ofSeconds(2));
        assertThat(SimulatorConfig.parseDuration("1m")).isEqualTo(Duration.ofMinutes(1));
        assertThat(SimulatorConfig.parseDuration("PT0.5S")).isEqualTo(Duration.ofMillis(500));
    }

    @Test
    void transportEndRequiresAFiniteRun() {
        assertThatThrownBy(() -> SimulatorConfig.parse(new String[] {"--transport-end", "--readings", "0"}))
                .hasMessageContaining("--transport-end requires --readings > 0");
    }

    @Test
    void invalidOptionsAreRejected() {
        assertThatThrownBy(() -> SimulatorConfig.parse(new String[] {"--devices", "0"}))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> SimulatorConfig.parse(new String[] {"--devices", "x"}))
                .hasMessageContaining("Not a number");
        assertThatThrownBy(() -> SimulatorConfig.parse(new String[] {"--interval", "0s"}))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> SimulatorConfig.parse(new String[] {"--env", "a/b"}))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> SimulatorConfig.parse(new String[] {"--device-prefix", "#"}))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> SimulatorConfig.parse(new String[] {"--bogus", "1"}))
                .hasMessageContaining("Unknown option");
        assertThatThrownBy(() -> SimulatorConfig.parse(new String[] {"--devices"}))
                .hasMessageContaining("Missing value");
    }
}
