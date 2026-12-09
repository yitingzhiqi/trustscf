package io.github.yitingzhiqi.trustscf.iot.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class IotTopicsTest {

    @Test
    void namesCarryTheEnvironmentPrefix() {
        assertThat(IotTopics.telemetry("dev", "DEV-000001")).isEqualTo("trustscf/dev/devices/DEV-000001/telemetry");
        assertThat(IotTopics.telemetryFilter("ci-7")).isEqualTo("trustscf/ci-7/devices/+/telemetry");
        assertThat(IotTopics.telemetryKafka("dev")).isEqualTo("dev.trustscf.iot.telemetry");
    }

    @Test
    void deviceIdIsExtractedOnlyFromTheSameEnvironment() {
        assertThat(IotTopics.deviceIdOf("dev", "trustscf/dev/devices/DEV-1/telemetry")).isEqualTo("DEV-1");
        assertThat(IotTopics.deviceIdOf("dev", "trustscf/prod/devices/DEV-1/telemetry")).isNull();
        assertThat(IotTopics.deviceIdOf("dev", "trustscf/dev/devices//telemetry")).isNull();
        assertThat(IotTopics.deviceIdOf("dev", "trustscf/dev/devices/a/b/telemetry")).isNull();
        assertThat(IotTopics.deviceIdOf("dev", null)).isNull();
    }

    @Test
    void wildcardsAndSeparatorsAreNotAllowedInNames() {
        for (var bad : new String[] {"+", "#", "a/b", "a.b", "", "x".repeat(65)}) {
            assertThatThrownBy(() -> IotTopics.telemetry("dev", bad)).as(bad).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> IotTopics.telemetryKafka(bad)).as(bad).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void eventIdIsDeviceAndSequence() {
        var reading = new TelemetryReading("DEV-9", "BATCH-1", 42, java.time.Instant.EPOCH, 4, 85, 23, 113, 90);
        assertThat(reading.eventId()).isEqualTo("DEV-9:42");
    }
}
