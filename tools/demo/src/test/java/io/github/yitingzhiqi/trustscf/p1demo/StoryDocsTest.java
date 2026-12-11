package io.github.yitingzhiqi.trustscf.p1demo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.yitingzhiqi.trustscf.reconcile.api.DocumentHashing;
import io.github.yitingzhiqi.trustscf.reconcile.api.DocumentType;
import io.github.yitingzhiqi.trustscf.reconcile.api.ReconDocument;
import io.github.yitingzhiqi.trustscf.reconcile.api.SourceParty;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.Test;

class StoryDocsTest {

    private static final LocalDate DAY = LocalDate.of(2026, 12, 9);
    private static final StoryDocs.ScfOutcome SCF = new StoryDocs.ScfOutcome("PO-42", 1200, new BigDecimal("86.50"),
            "CNY", "7", 1200, "9", new BigDecimal("103800.00"), "FIN-3");

    @Test
    void thePartiesPushInvoiceAndPaymentBuiltFromTheScfOutcome() {
        // Order and receipt are no longer pushed: they come from scf-core's events (T111).
        List<ReconDocument> docs = StoryDocs.partyDocuments("BATCH-00000", SCF, DAY);

        assertThat(docs).extracting(ReconDocument::docType).containsExactly(DocumentType.INVOICE,
                DocumentType.PAYMENT);
        assertThat(docs).extracting(ReconDocument::sourceParty).containsExactly(SourceParty.SELLER,
                SourceParty.BUYER);
        assertThat(docs.get(0).docNo()).isEqualTo("INV-9");
        assertThat(docs.get(0).orderNo()).isEqualTo("PO-42");
        assertThat(docs.get(0).quantity()).isEqualTo(1200);
        assertThat(docs.get(1).invoiceNo()).isEqualTo("INV-9");
        assertThat(docs.get(1).amount()).isEqualByComparingTo("103800.00");
        assertThat(docs).allSatisfy(d -> assertThat(d.businessKey()).startsWith("recon:BATCH-00000:"));
    }

    @Test
    void partialReceiptShowsUpInTheInvoice() {
        var partial = new StoryDocs.ScfOutcome("PO-42", 1200, new BigDecimal("86.50"), "CNY", "7", 1100, "9",
                new BigDecimal("95150.00"), "FIN-3");

        List<ReconDocument> docs = StoryDocs.partyDocuments("BATCH-00000", partial, DAY);

        assertThat(docs.get(0).quantity()).isEqualTo(1100);
        assertThat(docs.get(0).amount()).isEqualByComparingTo("95150.00");
    }

    @Test
    void tamperedInvoiceKeepsItsNumberButNotItsHash() {
        ReconDocument invoice = StoryDocs.partyDocuments("BATCH-00000", SCF, DAY).get(0);

        ReconDocument tampered = StoryDocs.tamperedInvoice(invoice);

        assertThat(tampered.businessKey()).isEqualTo(invoice.businessKey());
        assertThat(tampered.amount()).isEqualByComparingTo("114180.00");
        assertThat(DocumentHashing.hash(tampered).toHex()).isNotEqualTo(DocumentHashing.hash(invoice).toHex());
    }

    @Test
    void onlyInvoicesAreTampered() {
        ReconDocument payment = StoryDocs.partyDocuments("BATCH-00000", SCF, DAY).get(1);

        assertThatThrownBy(() -> StoryDocs.tamperedInvoice(payment)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void requestBodyLeavesAbsentFieldsNullAndKeepsTwoDecimals() {
        ReconDocument payment = StoryDocs.partyDocuments("BATCH-00000", SCF, DAY).get(1);

        var body = P1Demo.documentBody(payment);

        assertThat(body).containsEntry("docType", "PAYMENT").containsEntry("amount", "103800.00")
                .containsEntry("orderNo", null).containsEntry("quantity", null)
                .containsEntry("issuedOn", "2026-12-09");
    }
}
