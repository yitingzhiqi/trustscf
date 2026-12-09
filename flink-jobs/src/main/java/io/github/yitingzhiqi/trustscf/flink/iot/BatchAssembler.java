package io.github.yitingzhiqi.trustscf.flink.iot;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Turns the readings of one batch window into a {@link MerkleBatch}. The result depends only on the set of
 * readings, never on arrival order:
 * <ol>
 *   <li>dedupe on event id ({@code deviceId:seq}); iot-ingest can, rarely, publish the same reading twice.
 *       If two readings share an id but differ in bytes, the one with the smaller leaf hash (unsigned
 *       byte order) is kept and the other is counted as a conflict;</li>
 *   <li>sort by device id (ordinal string order; ids are ASCII), then by {@code seq} as a number;</li>
 *   <li>leaf = {@link MerkleTree#leafHash} of {@link TelemetryRecord#leafData()} (signed payload and its
 *       signature); root over the leaves in that order.</li>
 * </ol>
 * Used by the job and by the verifier, so both compute roots the same way.
 */
public final class BatchAssembler {

    /** Cold-chain fruit target range, docs/iot/telemetry-messages.md. */
    static final double COLD_CHAIN_MIN_C = 2.0;
    static final double COLD_CHAIN_MAX_C = 8.0;

    static final Comparator<TelemetryRecord> LEAF_ORDER =
            Comparator.comparing(TelemetryRecord::deviceId).thenComparingLong(TelemetryRecord::seq);

    private BatchAssembler() {
    }

    public static MerkleBatch assemble(String batchId, long windowStart, long windowEnd,
            Iterable<TelemetryRecord> readings) {
        Map<String, Candidate> byEventId = new HashMap<>();
        Map<String, Set<String>> variants = new HashMap<>();
        int total = 0;
        for (TelemetryRecord r : readings) {
            total++;
            Candidate candidate = new Candidate(r, MerkleTree.leafHash(r.leafData()));
            variants.computeIfAbsent(r.eventId(), id -> new HashSet<>()).add(r.rawPayload() + "/" + r.signature());
            byEventId.merge(r.eventId(), candidate,
                    (a, b) -> Arrays.compareUnsigned(a.leaf(), b.leaf()) <= 0 ? a : b);
        }
        if (byEventId.isEmpty()) {
            throw new IllegalArgumentException("A batch window needs at least one reading");
        }
        List<Candidate> leaves = new ArrayList<>(byEventId.values());
        leaves.sort(Comparator.comparing(Candidate::record, LEAF_ORDER));

        List<byte[]> leafHashes = new ArrayList<>(leaves.size());
        List<TelemetryRecord> ordered = new ArrayList<>(leaves.size());
        Set<String> devices = new HashSet<>();
        double tMin = Double.POSITIVE_INFINITY;
        double tMax = Double.NEGATIVE_INFINITY;
        double tSum = 0;
        double hMin = Double.POSITIVE_INFINITY;
        double hMax = Double.NEGATIVE_INFINITY;
        double hSum = 0;
        int excursions = 0;
        for (Candidate c : leaves) {
            TelemetryRecord r = c.record();
            leafHashes.add(c.leaf());
            ordered.add(r);
            devices.add(r.deviceId());
            tMin = Math.min(tMin, r.temperatureC());
            tMax = Math.max(tMax, r.temperatureC());
            tSum += r.temperatureC();
            hMin = Math.min(hMin, r.humidityPct());
            hMax = Math.max(hMax, r.humidityPct());
            hSum += r.humidityPct();
            if (r.temperatureC() < COLD_CHAIN_MIN_C || r.temperatureC() > COLD_CHAIN_MAX_C) {
                excursions++;
            }
        }
        int conflicts = variants.values().stream().mapToInt(v -> v.size() - 1).sum();
        int n = leaves.size();
        return new MerkleBatch(batchId, windowStart, windowEnd,
                HexFormat.of().formatHex(MerkleTree.root(leafHashes)), n, devices.size(), total - n, conflicts,
                tMin, tMax, tSum / n, hMin, hMax, hSum / n, excursions, BatchFileCodec.encode(ordered));
    }

    private record Candidate(TelemetryRecord record, byte[] leaf) {
    }
}
