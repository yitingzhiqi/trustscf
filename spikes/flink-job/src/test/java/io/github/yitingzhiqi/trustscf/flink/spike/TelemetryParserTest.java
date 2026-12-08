package io.github.yitingzhiqi.trustscf.flink.spike;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

class TelemetryParserTest {

    static String json(String eventId, String deviceId, Object time, Object temp, Object hum) {
        return "{\"eventId\":" + quote(eventId) + ",\"deviceId\":" + quote(deviceId)
                + ",\"batchId\":\"B-1\",\"eventTime\":" + time + ",\"temperatureC\":" + temp
                + ",\"humidityPct\":" + hum + "}";
    }

    private static String quote(String s) {
        return s == null ? "null" : "\"" + s + "\"";
    }

    @Test
    void parsesAValidReading() {
        assertThat(TelemetryParser.parse(json("E-1", "DEV-001", 1765000000123L, 4.5, 85)))
                .contains(new TelemetryEvent("E-1", "DEV-001", "B-1", 1765000000123L, 4.5, 85));
    }

    @Test
    void acceptsBoundaryValues() {
        assertThat(TelemetryParser.parse(json("E-1", "D", 1, -60, 0))).isPresent();
        assertThat(TelemetryParser.parse(json("E-1", "D", 1, 80, 100))).isPresent();
        assertThat(TelemetryParser.parse(json("E-1", "D", TelemetryParser.MAX_EVENT_TIME_MS, 5, 50)))
                .as("last instant the sink can store").isPresent();
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" ", "not json", "[]", "42", "{\"eventId\":\"E\"}", "{", "null"})
    void rejectsMalformedInput(String input) {
        assertThat(TelemetryParser.parse(input)).isEmpty();
    }

    @Test
    void rejectsOutOfRangeOrWronglyTypedFields() {
        assertThat(TelemetryParser.parse(json("E-1", "D", 1, -60.1, 50))).as("too cold").isEmpty();
        assertThat(TelemetryParser.parse(json("E-1", "D", 1, 80.1, 50))).as("too hot").isEmpty();
        assertThat(TelemetryParser.parse(json("E-1", "D", 1, 5, 100.1))).as("humidity").isEmpty();
        assertThat(TelemetryParser.parse(json("E-1", "D", 0, 5, 50))).as("time zero").isEmpty();
        assertThat(TelemetryParser.parse(json("E-1", "D", 1.5, 5, 50))).as("fractional time").isEmpty();
        assertThat(TelemetryParser.parse(json("E-1", "D", TelemetryParser.MAX_EVENT_TIME_MS + 1, 5, 50)))
                .as("beyond DateTime64 range").isEmpty();
        assertThat(TelemetryParser.parse(json("E-1", "D", Long.MAX_VALUE, 5, 50))).as("Long.MAX_VALUE").isEmpty();
        assertThat(TelemetryParser.parse(json("E-1", "D", "\"1\"", 5, 50))).as("time as text").isEmpty();
        assertThat(TelemetryParser.parse(json("E-1", "D", 1, "\"5\"", 50))).as("temp as text").isEmpty();
        assertThat(TelemetryParser.parse(json(null, "D", 1, 5, 50))).as("no event id").isEmpty();
    }

    @Test
    void rejectsIdsThatCouldInjectIntoDownstreamFormats() {
        assertThat(TelemetryParser.parse(json("E\\\",\\\"x", "D", 1, 5, 50))).isEmpty();
        assertThat(TelemetryParser.parse(json("E-1", "D 1", 1, 5, 50))).isEmpty();
        assertThat(TelemetryParser.parse(json("E-1", "D".repeat(65), 1, 5, 50))).isEmpty();
    }
}
