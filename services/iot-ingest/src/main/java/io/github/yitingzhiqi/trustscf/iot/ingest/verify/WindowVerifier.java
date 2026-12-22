package io.github.yitingzhiqi.trustscf.iot.ingest.verify;

import io.github.yitingzhiqi.trustscf.common.core.error.BusinessException;
import io.github.yitingzhiqi.trustscf.iot.ingest.query.BatchWindowRepository;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Optional;

/**
 * Checks one batch window end to end, like {@code make iot-batch-verify} (flink-jobs' BatchVerifier) but as a
 * read-only API for the web demo (T602): find the window flink-jobs recorded, fetch its original file from object
 * storage, recompute the Merkle root and ask the ledger whether that root is the anchored one. Any changed,
 * added or removed reading changes the root, so the answer is MISMATCH.
 */
public class WindowVerifier {

    /** Window label in ledger and object keys (flink-jobs BatchKeys). */
    static final DateTimeFormatter WINDOW_LABEL =
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmm'Z'").withZone(ZoneOffset.UTC);
    /** Asked of the ledger when the file yields no root at all, so the answer is never MATCH. */
    static final String NO_ROOT = "ff".repeat(32);

    public enum Status {
        /** The stored readings are the anchored ones. */
        MATCH,
        /** The file no longer yields the anchored root, or holds lines the job never writes. */
        MISMATCH,
        /** Nothing is anchored under this window yet (for example the anchor is still pending). */
        NOT_ANCHORED,
        /** No original under the derived object key. */
        OBJECT_MISSING
    }

    @Schema(name = "WindowVerification")
    public record Report(Status status, String anchorKey, String objectKey, String recomputedRoot, String onChainRoot,
            int readings, List<String> problems) {
    }

    private final String env;
    private final BatchWindowRepository windows;
    private final OriginalStore store;
    private final LedgerVerifier ledger;

    public WindowVerifier(String env, BatchWindowRepository windows, OriginalStore store, LedgerVerifier ledger) {
        this.env = env;
        this.windows = windows;
        this.store = store;
        this.ledger = ledger;
    }

    /** @param window window label such as {@code 20261209T0800Z}; the batch id is already validated */
    public Report verify(String batchId, String window) {
        long windowStart = parse(window);
        String anchorKey = "IOT:" + env + ":" + batchId + ":" + window;
        String objectKey = "iot-batches/" + env + "/" + batchId + "/" + window + ".ndjson";

        BatchWindowRepository.Row row = windows.windows(batchId, MAX_WINDOWS).stream()
                .filter(r -> clickhouseTime(r.windowStart()) == windowStart)
                .findFirst()
                .orElseThrow(() -> new BusinessException(VerifyErrorCode.WINDOW_NOT_FOUND));
        long windowEnd = clickhouseTime(row.windowEnd());

        Optional<byte[]> file = store.get(objectKey);
        if (file.isEmpty()) {
            return new Report(Status.OBJECT_MISSING, anchorKey, objectKey, null, null, 0, List.of());
        }
        BatchFile.Result result = BatchFile.verify(file.get(), batchId, windowStart, windowEnd);
        LedgerVerifier.Outcome onChain = ledger.verify(anchorKey,
                result.recomputedRoot() != null ? result.recomputedRoot() : NO_ROOT);
        Status status = switch (onChain.status()) {
            case NOT_ANCHORED -> Status.NOT_ANCHORED;
            case MATCH -> result.problems().isEmpty() ? Status.MATCH : Status.MISMATCH;
            case MISMATCH -> Status.MISMATCH;
        };
        return new Report(status, anchorKey, objectKey, result.recomputedRoot(), onChain.onChainHash(),
                result.readings(), result.problems());
    }

    /** Same bound as the window list (two weeks of 10-minute windows). */
    static final int MAX_WINDOWS = 2016;

    static long parse(String window) {
        try {
            long ms = Instant.from(WINDOW_LABEL.parse(window)).toEpochMilli();
            if (!WINDOW_LABEL.format(Instant.ofEpochMilli(ms)).equals(window)) {
                throw new BusinessException(VerifyErrorCode.INVALID_WINDOW);
            }
            return ms;
        } catch (java.time.DateTimeException e) {
            throw new BusinessException(VerifyErrorCode.INVALID_WINDOW);
        }
    }

    /** {@code 2026-12-09 08:00:00.000} (ClickHouse DateTime64 text, UTC). */
    static long clickhouseTime(String text) {
        return Instant.parse(text.replace(' ', 'T') + "Z").toEpochMilli();
    }
}
