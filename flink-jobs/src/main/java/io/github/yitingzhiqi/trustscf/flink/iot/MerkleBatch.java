package io.github.yitingzhiqi.trustscf.flink.iot;

/**
 * One shipment batch in one event-time window, ready to be stored and anchored. Everything here is a
 * pure function of the set of signed readings in the window, so recomputing the same window always gives
 * the same root and the same file bytes.
 *
 * @param merkleRoot                 64 lowercase hex digits
 * @param leafCount                  distinct readings (after dropping duplicate event ids)
 * @param duplicateCount             readings dropped because their event id was already present
 * @param conflictingDuplicateCount  of those, how many carried different bytes than the one kept
 * @param excursionCount             readings outside the 2-8 degC cold-chain range
 * @param file                       batch file content (NDJSON, leaf order), see {@link BatchFileCodec}
 */
public record MerkleBatch(
        String batchId,
        long windowStart,
        long windowEnd,
        String merkleRoot,
        int leafCount,
        int deviceCount,
        int duplicateCount,
        int conflictingDuplicateCount,
        double temperatureMin,
        double temperatureMax,
        double temperatureAvg,
        double humidityMin,
        double humidityMax,
        double humidityAvg,
        int excursionCount,
        byte[] file) {
}
