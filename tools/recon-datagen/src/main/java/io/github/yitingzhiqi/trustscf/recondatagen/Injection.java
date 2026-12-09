package io.github.yitingzhiqi.trustscf.recondatagen;

import java.util.Locale;

/**
 * Differences the generator can inject after the originals are anchored. Each one is applied to a
 * different order chain; {@link #expected} names the discrepancy type the reconcile service should
 * report for it.
 */
public enum Injection {
    /** Drop the goods receipt. */
    MISSING_RECEIPT("MISSING_RECEIPT"),
    /** Drop the invoice (its payment is then also reported as an orphan). */
    MISSING_INVOICE("MISSING_INVOICE"),
    /** Drop the payment. */
    MISSING_PAYMENT("MISSING_PAYMENT"),
    /** Lower the received quantity: the receipt was changed after anchoring. */
    RECEIPT_QUANTITY("RECEIPT_QUANTITY_MISMATCH"),
    /** Change the invoiced quantity after anchoring. */
    INVOICE_QUANTITY("INVOICE_QUANTITY_MISMATCH"),
    /** Raise the invoiced amount by 10% after anchoring (the payment then also differs). */
    INVOICE_AMOUNT("INVOICE_AMOUNT_MISMATCH"),
    /** Lower the paid amount by 5% after anchoring. */
    PAYMENT_AMOUNT("PAYMENT_AMOUNT_MISMATCH"),
    /** Add a second, never anchored invoice for the same order. */
    DUPLICATE_INVOICE("DUPLICATE_INVOICE"),
    /** Add a second, never anchored payment of the full amount. */
    DUPLICATE_PAYMENT("DUPLICATE_PAYMENT"),
    /** Submit the anchored invoice and an altered copy under the same number. */
    CONFLICTING_VERSION("CONFLICTING_VERSIONS");

    private final String expected;

    Injection(String expected) {
        this.expected = expected;
    }

    public String expected() {
        return expected;
    }

    /** Command-line name, e.g. {@code missing-receipt}. */
    public String cliName() {
        return name().toLowerCase(Locale.ROOT).replace('_', '-');
    }

    public static Injection fromCli(String name) {
        for (Injection i : values()) {
            if (i.cliName().equals(name)) {
                return i;
            }
        }
        throw new IllegalArgumentException("Unknown injection '" + name + "'");
    }
}
