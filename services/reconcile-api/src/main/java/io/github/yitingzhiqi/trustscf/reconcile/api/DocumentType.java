package io.github.yitingzhiqi.trustscf.reconcile.api;

/** The four kinds of reconciliation documents. The name appears in business keys and canonical JSON. */
public enum DocumentType {
    /** Purchase order: quantity and amount the buyer committed to. */
    ORDER,
    /** Goods receipt: quantity actually received, linked to an order by order number. */
    RECEIPT,
    /** Invoice: quantity and amount billed, linked to an order by order number. */
    INVOICE,
    /** Payment: amount paid, linked to an invoice by invoice number. */
    PAYMENT
}
