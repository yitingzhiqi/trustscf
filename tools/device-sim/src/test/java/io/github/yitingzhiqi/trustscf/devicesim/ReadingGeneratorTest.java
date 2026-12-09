package io.github.yitingzhiqi.trustscf.devicesim;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.yitingzhiqi.trustscf.iot.api.TelemetryReading;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class ReadingGeneratorTest {

    private static List<TelemetryReading> generate(long seed, int deviceIndex, int count) {
        var generator = new ReadingGenerator("DEV-000001", "BATCH-00000", seed, deviceIndex);
        var readings = new ArrayList<TelemetryReading>();
        for (int i = 1; i <= count; i++) {
            readings.add(generator.next(i, Instant.EPOCH.plusSeconds(i)));
        }
        return readings;
    }

    @Test
    void sameSeedGivesTheSameReadings() {
        assertThat(generate(42, 3, 200)).isEqualTo(generate(42, 3, 200));
        assertThat(generate(42, 3, 50)).isNotEqualTo(generate(43, 3, 50));
        assertThat(generate(42, 3, 50)).isNotEqualTo(generate(42, 4, 50));
    }

    @Test
    void valuesStayPhysicallyPlausible() {
        for (var r : generate(7, 0, 20_000)) {
            assertThat(r.temperature()).isBetween(-5.0, 15.0);
            assertThat(r.humidity()).isBetween(0.0, 100.0);
            assertThat(r.latitude()).isBetween(15.0, 32.0);
            assertThat(r.longitude()).isBetween(100.0, 124.0);
            assertThat(r.battery()).isBetween(0.0, 100.0);
        }
    }

    @Test
    void mostReadingsAreInTheColdChainRangeWithOccasionalExcursions() {
        var readings = generate(11, 0, 20_000);
        long inRange = readings.stream().filter(r -> r.temperature() >= ReadingGenerator.TARGET_TEMP_LOW
                && r.temperature() <= ReadingGenerator.TARGET_TEMP_HIGH).count();
        long excursions = readings.stream().filter(r -> r.temperature() > ReadingGenerator.TARGET_TEMP_HIGH).count();

        assertThat(inRange).isGreaterThan(18_000);
        assertThat(excursions).isPositive();
    }

    @Test
    void sequenceTimestampAndIdsComeFromTheCaller() {
        var reading = new ReadingGenerator("DEV-000009", "BATCH-00002", 1, 9).next(77, Instant.parse("2026-12-09T00:00:00Z"));

        assertThat(reading.deviceId()).isEqualTo("DEV-000009");
        assertThat(reading.batchId()).isEqualTo("BATCH-00002");
        assertThat(reading.seq()).isEqualTo(77);
        assertThat(reading.ts()).isEqualTo(Instant.parse("2026-12-09T00:00:00Z"));
        assertThat(reading.eventId()).isEqualTo("DEV-000009:77");
    }
}
