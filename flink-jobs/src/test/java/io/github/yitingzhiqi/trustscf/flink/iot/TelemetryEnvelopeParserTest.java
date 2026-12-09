package io.github.yitingzhiqi.trustscf.flink.iot;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class TelemetryEnvelopeParserTest {

    private static final Instant TS = Instant.parse("2026-12-09T08:00:00.123Z");

    @Test
    void readsTheSignedPayloadNotTheDecodedCopy() {
        String payload = Readings.payload("DEV-000001", "BATCH-00000", 42, TS, 4.37);
        // A tampered decoded copy next to an untouched payload: the payload wins.
        String envelope = Readings.envelope(payload).replace("\"temperature\":4.37", "\"temperature\":99.0");

        TelemetryRecord r = TelemetryEnvelopeParser.parse(envelope).orElseThrow();

        assertThat(r.eventId()).isEqualTo("DEV-000001:42");
        assertThat(r.deviceId()).isEqualTo("DEV-000001");
        assertThat(r.batchId()).isEqualTo("BATCH-00000");
        assertThat(r.seq()).isEqualTo(42);
        assertThat(r.eventTime()).isEqualTo(TS.toEpochMilli());
        assertThat(r.temperatureC()).isEqualTo(4.37);
        assertThat(r.humidityPct()).isEqualTo(88.1);
        assertThat(new String(r.payloadBytes(), StandardCharsets.UTF_8)).isEqualTo(payload);
    }

    @Test
    void keepsReadingsOutsideTheColdChainRange() {
        // Excursions are exactly what must be provable later, so they are anchored too.
        String payload = Readings.payload("DEV-000001", "BATCH-00000", 1, TS, 35.0);
        assertThat(TelemetryEnvelopeParser.parse(Readings.envelope(payload))).isPresent();
    }

    @Test
    void rejectsAnEnvelopeWhoseEventIdDoesNotNameThePayload() {
        String payload = Readings.payload("DEV-000001", "BATCH-00000", 42, TS, 4.0);
        assertThat(TelemetryEnvelopeParser.parse(Readings.envelope(payload, "DEV-000001:43"))).isEmpty();
    }

    @Test
    void rejectsAnotherSchemaVersion() {
        String payload = Readings.payload("DEV-000001", "BATCH-00000", 1, TS, 4.0);
        assertThat(TelemetryEnvelopeParser.parse(Readings.envelope(payload).replace("\"schemaVersion\":1",
                "\"schemaVersion\":2"))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "", " ", "not json", "[]", "{}", "null",
        "{\"schemaVersion\":1,\"eventId\":\"D:1\",\"rawPayload\":\"%%%\",\"signature\":\"AA==\"}",
        "{\"schemaVersion\":1,\"eventId\":\"D:1\",\"rawPayload\":\"e30=\",\"signature\":\"AA==\"}",
        "{\"schemaVersion\":\"1\",\"eventId\":\"D:1\",\"rawPayload\":\"e30=\",\"signature\":\"AA==\"}"
    })
    void dropsMalformedEnvelopes(String json) {
        assertThat(TelemetryEnvelopeParser.parse(json)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
        // missing or mistyped fields, ids outside the key alphabet, bad timestamps
        "{\"batchId\":\"B\",\"seq\":1,\"ts\":\"2026-12-09T08:00:00Z\",\"temperature\":4,\"humidity\":80}",
        "{\"deviceId\":\"D\",\"batchId\":\"B\",\"seq\":\"1\",\"ts\":\"2026-12-09T08:00:00Z\",\"temperature\":4,\"humidity\":80}",
        "{\"deviceId\":\"D\",\"batchId\":\"B\",\"seq\":0,\"ts\":\"2026-12-09T08:00:00Z\",\"temperature\":4,\"humidity\":80}",
        "{\"deviceId\":\"D\",\"batchId\":\"B\",\"seq\":1.5,\"ts\":\"2026-12-09T08:00:00Z\",\"temperature\":4,\"humidity\":80}",
        "{\"deviceId\":\"D\",\"batchId\":\"B:1\",\"seq\":1,\"ts\":\"2026-12-09T08:00:00Z\",\"temperature\":4,\"humidity\":80}",
        "{\"deviceId\":\"D/1\",\"batchId\":\"B\",\"seq\":1,\"ts\":\"2026-12-09T08:00:00Z\",\"temperature\":4,\"humidity\":80}",
        "{\"deviceId\":\"D\",\"batchId\":\"B\",\"seq\":1,\"ts\":\"yesterday\",\"temperature\":4,\"humidity\":80}",
        "{\"deviceId\":\"D\",\"batchId\":\"B\",\"seq\":1,\"ts\":\"2300-01-01T00:00:00Z\",\"temperature\":4,\"humidity\":80}",
        "{\"deviceId\":\"D\",\"batchId\":\"B\",\"seq\":1,\"ts\":\"2026-12-09T08:00:00Z\",\"temperature\":\"4\",\"humidity\":80}",
        "{\"deviceId\":\"D\",\"batchId\":\"B\",\"seq\":1,\"ts\":\"2026-12-09T08:00:00Z\",\"temperature\":4}"
    })
    void dropsInvalidPayloads(String payload) {
        String envelope = "{\"schemaVersion\":1,\"eventId\":\"D:1\",\"rawPayload\":\""
                + Base64.getEncoder().encodeToString(payload.getBytes(StandardCharsets.UTF_8))
                + "\",\"signature\":\"AAAA\"}";
        assertThat(TelemetryEnvelopeParser.parse(envelope)).isEmpty();
    }

    @Test
    void dropsOversizedPayloadsAndEmptySignatures() {
        byte[] big = new byte[TelemetryRecords.MAX_PAYLOAD_BYTES + 1];
        assertThat(TelemetryRecords.fromPayload(big, "AAAA")).isEmpty();
        byte[] ok = Readings.payload("D", "B", 1, TS, 4).getBytes(StandardCharsets.UTF_8);
        assertThat(TelemetryRecords.fromPayload(ok, "")).isEmpty();
        assertThat(TelemetryRecords.fromPayload(ok, "AAAA")).isPresent();
    }
}
