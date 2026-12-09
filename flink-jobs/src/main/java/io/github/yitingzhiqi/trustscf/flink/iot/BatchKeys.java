package io.github.yitingzhiqi.trustscf.flink.iot;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.regex.Pattern;

/**
 * Names derived from (environment, shipment batch, window start) only, so anyone holding a batch number
 * and a window can find both the original file and the on-chain record:
 * <ul>
 *   <li>ledger business key: {@code IOT:<env>:<batchId>:<yyyyMMdd'T'HHmm'Z'>}</li>
 *   <li>object key: {@code iot-batches/<env>/<batchId>/<yyyyMMdd'T'HHmm'Z'>.ndjson}</li>
 * </ul>
 * The environment is part of both names because environments may share one chain and one bucket
 * (AGENTS.md 5.1). Windows are aligned to the minute in UTC.
 */
public final class BatchKeys {

    /** Ledger keys are at most 128 characters: "IOT:" + 32 + ":" + 64 + ":" + 14 = 115. */
    static final Pattern ENV = Pattern.compile("[A-Za-z0-9_-]{1,32}");
    static final DateTimeFormatter WINDOW_LABEL =
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmm'Z'").withZone(ZoneOffset.UTC);

    private BatchKeys() {
    }

    public static String windowLabel(long windowStartMs) {
        if (windowStartMs % 60_000 != 0) {
            throw new IllegalArgumentException("Window start must be on a whole minute: " + windowStartMs);
        }
        return WINDOW_LABEL.format(Instant.ofEpochMilli(windowStartMs));
    }

    public static String businessKey(String env, String batchId, long windowStartMs) {
        return "IOT:" + env(env) + ":" + batchId(batchId) + ":" + windowLabel(windowStartMs);
    }

    public static String objectKey(String env, String batchId, long windowStartMs) {
        return "iot-batches/" + env(env) + "/" + batchId(batchId) + "/" + windowLabel(windowStartMs) + ".ndjson";
    }

    /** Accepts a window label ({@code 20261209T0800Z}) or an ISO-8601 instant ({@code 2026-12-09T08:00:00Z}). */
    public static long parseWindowStart(String text) {
        try {
            Instant start = text.contains("-") ? Instant.parse(text) : Instant.from(WINDOW_LABEL.parse(text));
            long ms = start.toEpochMilli();
            windowLabel(ms);
            return ms;
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("Window start must look like 20261209T0800Z or 2026-12-09T08:00:00Z: "
                    + text, e);
        }
    }

    public static String env(String env) {
        if (env == null || !ENV.matcher(env).matches()) {
            throw new IllegalArgumentException("Environment must match " + ENV.pattern());
        }
        return env;
    }

    static String batchId(String batchId) {
        if (!TelemetryRecords.isId(batchId)) {
            throw new IllegalArgumentException("Batch id must match " + TelemetryRecords.ID.pattern());
        }
        return batchId;
    }
}
