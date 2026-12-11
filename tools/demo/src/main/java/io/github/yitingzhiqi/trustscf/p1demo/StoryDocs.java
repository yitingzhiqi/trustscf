package io.github.yitingzhiqi.trustscf.p1demo;

import io.github.yitingzhiqi.trustscf.reconcile.api.DocumentType;
import io.github.yitingzhiqi.trustscf.reconcile.api.ReconDocument;
import io.github.yitingzhiqi.trustscf.reconcile.api.SourceParty;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.List;

/**
 * The reconciliation documents the demo's parties push themselves, built from what scf-core answered.
 *
 * <p>Since T111 the order and the goods receipt reach reconcile as scf-core's own events, anchored by
 * scf-core. The invoice (seller) and the payment are not scf-core's documents: their parties anchor and push
 * them (ADR-0013). This driver plays those two parties, so the numbers match the business flow exactly.
 */
public final class StoryDocs {

    private StoryDocs() {
    }

    /** What the scf-core steps produced; enough to issue the order, receipt, invoice and payment. */
    public record ScfOutcome(String orderNo, int orderedQuantity, BigDecimal unitPrice, String currency, String receiptId,
            int receivedQuantity, String receivableId, BigDecimal receivableAmount, String financingNo) {
    }

    /**
     * Invoice (seller) and payment (buyer pays the invoice at maturity, which repays the financing), in that
     * order.
     */
    public static List<ReconDocument> partyDocuments(String batchNo, ScfOutcome s, LocalDate day) {
        String invoiceNo = "INV-" + s.receivableId();
        return List.of(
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
