package io.github.yitingzhiqi.trustscf.reconcile.api;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * One reconciliation document as its source party issued it. Validated on construction so that an
 * invalid document can neither be hashed nor stored.
 *
 * <p>Fields by type ("required" / "absent"; anything else is rejected):
 * <ul>
 *   <li>ORDER: {@code orderNo} equal to {@code docNo}, quantity, amount, currency; no invoiceNo</li>
 *   <li>RECEIPT: orderNo, quantity; no amount, currency or invoiceNo</li>
 *   <li>INVOICE: orderNo, quantity, amount, currency; no invoiceNo</li>
 *   <li>PAYMENT: invoiceNo, amount, currency; no orderNo or quantity</li>
 * </ul>
 * Identifiers use {@code [A-Za-z0-9][A-Za-z0-9._-]*}, at most {@value #MAX_ID_LENGTH} characters: no
 * colon, so the business key {@code recon:<batch>:<type>:<docNo>} stays unambiguous. Amounts are
 * positive with at most two decimals and at most 16 integer digits (DECIMAL(18,2)).
 *
 * @param issuedOn optional issue date, hashed when present
 */
public record ReconDocument(
        String batchNo,
        DocumentType docType,
        String docNo,
        SourceParty sourceParty,
        String orderNo,
        String invoiceNo,
        Integer quantity,
        BigDecimal amount,
        String currency,
        LocalDate issuedOn) {

    public static final int MAX_ID_LENGTH = 40;
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]*");
    private static final Pattern CURRENCY = Pattern.compile("[A-Z]{3}");
    private static final BigDecimal MAX_AMOUNT = new BigDecimal("9999999999999999.99");

    public ReconDocument {
        id("batchNo", batchNo);
        Objects.requireNonNull(docType, "docType");
        id("docNo", docNo);
        Objects.requireNonNull(sourceParty, "sourceParty");
        boolean needsOrder = docType != DocumentType.PAYMENT;
        boolean needsQuantity = docType != DocumentType.PAYMENT;
        boolean needsAmount = docType != DocumentType.RECEIPT;
        presence("orderNo", orderNo, needsOrder, docType);
        presence("invoiceNo", invoiceNo, docType == DocumentType.PAYMENT, docType);
        presence("quantity", quantity, needsQuantity, docType);
        presence("amount", amount, needsAmount, docType);
        presence("currency", currency, needsAmount, docType);
        if (orderNo != null) {
            id("orderNo", orderNo);
        }
        if (invoiceNo != null) {
            id("invoiceNo", invoiceNo);
        }
        if (docType == DocumentType.ORDER && !docNo.equals(orderNo)) {
            throw new IllegalArgumentException("An order's orderNo must equal its docNo");
        }
        if (quantity != null && quantity < 1) {
            throw new IllegalArgumentException("quantity must be at least 1");
        }
        if (amount != null) {
            if (amount.signum() <= 0 || amount.stripTrailingZeros().scale() > 2
                    || amount.compareTo(MAX_AMOUNT) > 0) {
                throw new IllegalArgumentException(
                        "amount must be positive, have at most 2 decimals and be at most " + MAX_AMOUNT.toPlainString());
            }
            amount = amount.setScale(2);
        }
        if (currency != null && !CURRENCY.matcher(currency).matches()) {
            throw new IllegalArgumentException("currency must be three upper-case letters (ISO 4217)");
        }
    }

    /** Key that the document's hash is anchored under: {@code recon:<batchNo>:<docType>:<docNo>}. */
    public String businessKey() {
        return "recon:" + batchNo + ":" + docType.name() + ":" + docNo;
    }

    private static void id(String name, String value) {
        Objects.requireNonNull(value, name);
        if (value.length() > MAX_ID_LENGTH || !ID.matcher(value).matches()) {
            throw new IllegalArgumentException(
                    name + " must match " + ID.pattern() + " and be at most " + MAX_ID_LENGTH + " characters");
        }
    }

    private static void presence(String name, Object value, boolean required, DocumentType type) {
        if (required && value == null) {
            throw new IllegalArgumentException(name + " is required for " + type);
        }
        if (!required && value != null) {
            throw new IllegalArgumentException(name + " must be absent for " + type);
        }
    }
}
