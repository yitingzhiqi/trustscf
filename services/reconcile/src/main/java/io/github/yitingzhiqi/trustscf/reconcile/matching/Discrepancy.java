package io.github.yitingzhiqi.trustscf.reconcile.matching;

import io.github.yitingzhiqi.trustscf.reconcile.document.StoredDocument;
import java.math.BigDecimal;
import java.util.List;
import java.util.Objects;

/**
 * One finding of a reconciliation run.
 *
 * @param orderNo the order the finding is about, when there is one
 * @param invoiceNo the invoice the finding is about, when there is one
 * @param documents every document involved, with its source party
 * @param quantityDiff actual minus expected quantity (received or invoiced minus ordered); null when
 *     the finding is not about quantities
 * @param amountDiff actual minus expected amount (invoiced minus ordered, or paid minus invoiced);
 *     null when the finding is not about amounts or the currencies differ
 * @param currency currency of {@code amountDiff}
 */
public record Discrepancy(DiscrepancyType type, String orderNo, String invoiceNo, List<StoredDocument> documents,
        Integer quantityDiff, BigDecimal amountDiff, String currency) {

    public Discrepancy {
        Objects.requireNonNull(type, "type");
        documents = List.copyOf(documents);
        if (documents.isEmpty()) {
            throw new IllegalArgumentException("A discrepancy involves at least one document");
        }
    }
}
