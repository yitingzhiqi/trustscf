package io.github.yitingzhiqi.trustscf.scf.events;

import java.util.regex.Pattern;

/**
 * Shipment batch number an order carries (T111): the IoT {@code batchId} of the goods' telemetry and the
 * reconciliation batch of the order's documents. It must be valid in both places, so it is the
 * intersection of the two alphabets: IoT allows {@code [A-Za-z0-9_-]{1,64}}, reconcile identifiers
 * {@code [A-Za-z0-9][A-Za-z0-9._-]*} up to 40 characters.
 */
public final class BatchNumbers {

    public static final String PATTERN = "[A-Za-z0-9][A-Za-z0-9_-]{0,39}";

    private static final Pattern COMPILED = Pattern.compile(PATTERN);

    private BatchNumbers() {
    }

    public static boolean isValid(String batchNo) {
        return batchNo != null && COMPILED.matcher(batchNo).matches();
    }
}
