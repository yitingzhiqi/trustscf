package io.github.yitingzhiqi.trustscf.reconcile.matching;

/**
 * What a discrepancy is. The matching rules behind each one are in docs/reconcile/matching-rules.md.
 * Never change the meaning of a released name; clients and stored runs depend on it.
 */
public enum DiscrepancyType {
    /** An order has no goods receipt. */
    MISSING_RECEIPT,
    /** An order has no invoice. */
    MISSING_INVOICE,
    /** An invoice has no payment. */
    MISSING_PAYMENT,
    /** Received quantity (sum of the order's receipts) differs from the ordered quantity. */
    RECEIPT_QUANTITY_MISMATCH,
    /** Invoiced quantity differs from the ordered quantity. */
    INVOICE_QUANTITY_MISMATCH,
    /** Invoiced amount differs from the order amount. */
    INVOICE_AMOUNT_MISMATCH,
    /** Paid amount (sum of the invoice's payments) differs from the invoiced amount. */
    PAYMENT_AMOUNT_MISMATCH,
    /** More than one invoice for one order. */
    DUPLICATE_INVOICE,
    /** More than one payment for one invoice, and together they pay more than the invoice. */
    DUPLICATE_PAYMENT,
    /** Two linked documents use different currencies, so their amounts are not compared. */
    CURRENCY_MISMATCH,
    /** One document number arrived with different contents: the dispute that arbitration settles. */
    CONFLICTING_VERSIONS,
    /** A receipt or invoice for an unknown order, or a payment for an unknown invoice. */
    ORPHAN_DOCUMENT
}
