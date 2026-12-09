package io.github.yitingzhiqi.trustscf.flink.iot;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;

class BatchAssemblerTest {

    static final long START = Instant.parse("2026-12-09T08:00:00Z").toEpochMilli();
    static final long END = START + 600_000;

    static List<TelemetryRecord> sample() {
        List<TelemetryRecord> list = new ArrayList<>();
        for (int d = 1; d <= 3; d++) {
            for (int seq = 1; seq <= 11; seq++) {
                list.add(Readings.record("DEV-00000" + d, "BATCH-00000", seq,
                        Instant.ofEpochMilli(START + seq * 1000L + d), 3.0 + seq * 0.5));
            }
        }
        return list;
    }

    @Test
    void resultDoesNotDependOnArrivalOrder() {
        List<TelemetryRecord> readings = sample();
        MerkleBatch first = BatchAssembler.assemble("BATCH-00000", START, END, readings);
        for (long seed = 0; seed < 5; seed++) {
            List<TelemetryRecord> shuffled = new ArrayList<>(readings);
            Collections.shuffle(shuffled, new Random(seed));
            MerkleBatch again = BatchAssembler.assemble("BATCH-00000", START, END, shuffled);
            assertThat(again.merkleRoot()).isEqualTo(first.merkleRoot());
            assertThat(again.file()).isEqualTo(first.file());
        }
    }

    @Test
    void leavesAreSortedByDeviceThenNumericSeq() {
        MerkleBatch batch = BatchAssembler.assemble("BATCH-00000", START, END, sample());
        List<String> ids = BatchFileCodec.decode(batch.file()).stream()
                .map(l -> l.record().orElseThrow().eventId()).toList();
        assertThat(ids.subList(0, 11)).containsExactly("DEV-000001:1", "DEV-000001:2", "DEV-000001:3",
                "DEV-000001:4", "DEV-000001:5", "DEV-000001:6", "DEV-000001:7", "DEV-000001:8", "DEV-000001:9",
                "DEV-000001:10", "DEV-000001:11");
        assertThat(ids.get(11)).isEqualTo("DEV-000002:1");

        List<byte[]> leaves = BatchFileCodec.decode(batch.file()).stream()
                .map(l -> MerkleTree.leafHash(l.record().orElseThrow().leafData())).toList();
        assertThat(batch.merkleRoot()).isEqualTo(HexFormat.of().formatHex(MerkleTree.root(leaves)));
    }

    @Test
    void duplicateEventIdsCountOnce() {
        List<TelemetryRecord> readings = new ArrayList<>(sample());
        MerkleBatch clean = BatchAssembler.assemble("BATCH-00000", START, END, readings);
        readings.add(readings.get(4));
        readings.add(readings.get(20));
        MerkleBatch withDuplicates = BatchAssembler.assemble("BATCH-00000", START, END, readings);

        assertThat(withDuplicates.merkleRoot()).isEqualTo(clean.merkleRoot());
        assertThat(withDuplicates.leafCount()).isEqualTo(33);
        assertThat(withDuplicates.duplicateCount()).isEqualTo(2);
        assertThat(withDuplicates.conflictingDuplicateCount()).isZero();
    }

    @Test
    void conflictingDuplicatesResolveTheSameWayInAnyOrder() {
        Instant ts = Instant.ofEpochMilli(START + 5_000);
        TelemetryRecord a = Readings.record("DEV-000001", "BATCH-00000", 7, ts, 4.0);
        TelemetryRecord b = Readings.record("DEV-000001", "BATCH-00000", 7, ts, 9.0);
        MerkleBatch ab = BatchAssembler.assemble("BATCH-00000", START, END, List.of(a, b));
        MerkleBatch ba = BatchAssembler.assemble("BATCH-00000", START, END, List.of(b, a));

        assertThat(ab.merkleRoot()).isEqualTo(ba.merkleRoot());
        assertThat(ab.leafCount()).isEqualTo(1);
        assertThat(ab.conflictingDuplicateCount()).isEqualTo(1);
        byte[] la = MerkleTree.leafHash(a.leafData());
        byte[] lb = MerkleTree.leafHash(b.leafData());
        String kept = java.util.Arrays.compareUnsigned(la, lb) <= 0 ? HexFormat.of().formatHex(la)
                : HexFormat.of().formatHex(lb);
        assertThat(ab.merkleRoot()).isEqualTo(kept);
    }

    @Test
    void anyChangedReadingChangesTheRoot() {
        List<TelemetryRecord> readings = sample();
        String root = BatchAssembler.assemble("BATCH-00000", START, END, readings).merkleRoot();
        List<TelemetryRecord> changed = new ArrayList<>(readings);
        TelemetryRecord r = readings.get(17);
        changed.set(17, Readings.record(r.deviceId(), r.batchId(), r.seq(), Instant.ofEpochMilli(r.eventTime()),
                r.temperatureC() + 0.01));
        assertThat(BatchAssembler.assemble("BATCH-00000", START, END, changed).merkleRoot()).isNotEqualTo(root);
        assertThat(BatchAssembler.assemble("BATCH-00000", START, END, readings.subList(1, readings.size()))
                .merkleRoot()).isNotEqualTo(root);
    }

    @Test
    void leafCoversPayloadAndSignatureWithALengthPrefix() {
        TelemetryRecord r = sample().getFirst();
        byte[] payload = r.payloadBytes();
        byte[] leaf = r.leafData();
        assertThat(java.nio.ByteBuffer.wrap(leaf).getInt()).isEqualTo(payload.length);
        assertThat(java.util.Arrays.copyOfRange(leaf, 4, 4 + payload.length)).isEqualTo(payload);
        assertThat(java.util.Arrays.copyOfRange(leaf, 4 + payload.length, leaf.length))
                .isEqualTo(java.util.Base64.getDecoder().decode(r.signature()));
    }

    @Test
    void aggregatesTheWindow() {
        MerkleBatch b = BatchAssembler.assemble("BATCH-00000", START, END, sample());
        assertThat(b.deviceCount()).isEqualTo(3);
        assertThat(b.temperatureMin()).isEqualTo(3.5);
        assertThat(b.temperatureMax()).isEqualTo(8.5);
        assertThat(b.temperatureAvg()).isEqualTo(6.0);
        assertThat(b.humidityAvg()).isEqualTo(88.1, org.assertj.core.data.Offset.offset(1e-9));
        // 8.5 is outside 2-8 degC: seq 11 on each of the three devices.
        assertThat(b.excursionCount()).isEqualTo(3);
        assertThat(b.windowStart()).isEqualTo(START);
        assertThat(b.windowEnd()).isEqualTo(END);
    }

    @Test
    void fileRoundTripsAndHoldsOnlySignedBytes() {
        List<TelemetryRecord> readings = sample();
        MerkleBatch b = BatchAssembler.assemble("BATCH-00000", START, END, readings);
        String first = new String(b.file(), StandardCharsets.UTF_8).lines().findFirst().orElseThrow();
        assertThat(first).startsWith("{\"eventId\":\"DEV-000001:1\",\"rawPayload\":\"").contains("\"signature\":\"")
                .doesNotContain("receivedAt");
        assertThat(BatchFileCodec.decode(b.file())).hasSize(33).allSatisfy(l -> assertThat(l.record()).isPresent());
    }

    @Test
    void emptyWindowIsRejected() {
        assertThatThrownBy(() -> BatchAssembler.assemble("B", START, END, List.of()))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
