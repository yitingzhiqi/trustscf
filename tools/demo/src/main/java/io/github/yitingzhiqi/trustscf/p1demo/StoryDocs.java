package io.github.yitingzhiqi.trustscf.p1demo;

import io.github.yitingzhiqi.trustscf.reconcile.api.DocumentType;
import io.github.yitingzhiqi.trustscf.reconcile.api.ReconDocument;
import io.github.yitingzhiqi.trustscf.reconcile.api.SourceParty;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.List;

/**
 * The four reconciliation documents of the demo order, built from what scf-core answered.
 *
 * <p>ADR-0013: each source party pushes its own documents to reconcile; reconcile never reads scf-core.
 * In the demo this driver plays those parties, so the documents carry exactly the numbers the business
 * flow produced. A real deployment would have each party's system push them (P2 backlog).
 */
final class StoryDocs {

    private StoryDocs() {
    }

    /** What the scf-core steps produced; enough to issue the order, receipt, invoice and payment. */
    record ScfOutcome(String orderNo, int orderedQuantity, BigDecimal unitPrice, String currency, String receiptId,
            int receivedQuantity, String receivableId, BigDecimal receivableAmount, String financingNo) {
    }

    /**
     * Order (buyer), goods receipt (logistics), invoice (seller) and payment (buyer pays the invoice at
     * maturity, which repays the financing), in that order.
     */
    static List<ReconDocument> documents(String batchNo, ScfOutcome s, LocalDate day) {
        BigDecimal orderAmount = s.unitPrice().multiply(BigDecimal.valueOf(s.orderedQuantity()));
        String invoiceNo = "INV-" + s.receivableId();
        return List.of(
                new ReconDocument(batchNo, DocumentType.ORDER, s.orderNo(), SourceParty.BUYER, s.orderNo(), null,
                        s.orderedQuantity(), orderAmount, s.currency(), day),
                new ReconDocument(batchNo, DocumentType.RECEIPT, "GR-" + s.receiptId(), SourceParty.LOGISTICS,
                        s.orderNo(), null, s.receivedQuantity(), null, null, day),
                new ReconDocument(batchNo, DocumentType.INVOICE, invoiceNo, SourceParty.SELLER, s.orderNo(), null,
                        s.receivedQuantity(), s.receivableAmount(), s.currency(), day),
                new ReconDocument(batchNo, DocumentType.PAYMENT, "PAY-" + s.receivableId(), SourceParty.BUYER, null,
                        invoiceNo, null, s.receivableAmount(), s.currency(), day));
    }

    /**
     * The seller's invoice edited after it was anchored: same number, amount raised by 10%. Never anchored,
     * so arbitration must call it TAMPERED and the original MATCH.
     */
    static ReconDocument tamperedInvoice(ReconDocument invoice) {
        if (invoice.docType() != DocumentType.INVOICE) {
            throw new IllegalArgumentException("Only an invoice is tampered in the demo, got " + invoice.docType());
        }
        BigDecimal raised = invoice.amount().multiply(new BigDecimal("1.10")).setScale(2, RoundingMode.HALF_UP);
        return new ReconDocument(invoice.batchNo(), invoice.docType(), invoice.docNo(), invoice.sourceParty(),
                invoice.orderNo(), invoice.invoiceNo(), invoice.quantity(), raised, invoice.currency(),
                invoice.issuedOn());
    }
}
