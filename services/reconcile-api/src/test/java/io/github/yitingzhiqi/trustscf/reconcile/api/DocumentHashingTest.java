package io.github.yitingzhiqi.trustscf.reconcile.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.time.LocalDate;
import org.junit.jupiter.api.Test;

class DocumentHashingTest {

    private static ReconDocument invoice(String amount) {
        return new ReconDocument("B20261209", DocumentType.INVOICE, "INV-0001", SourceParty.SELLER, "PO-0001", null,
                120, new BigDecimal(amount), "CNY", LocalDate.of(2026, 12, 9));
    }

    @Test
    void canonicalJsonSortsKeysWritesNoWhitespaceAndFixedPointAmounts() {
        assertThat(DocumentHashing.canonicalJson(invoice("12000.5"))).isEqualTo(
                "{\"amount\":\"12000.50\",\"batchNo\":\"B20261209\",\"currency\":\"CNY\",\"docNo\":\"INV-0001\","
                        + "\"docType\":\"INVOICE\",\"issuedOn\":\"2026-12-09\",\"orderNo\":\"PO-0001\","
                        + "\"quantity\":120,\"sourceParty\":\"SELLER\"}");
    }

    /** Golden value computed outside Java (Python hashlib) from the canonical JSON above. */
    @Test
    void hashIsSha256OfTheCanonicalJson() {
        assertThat(DocumentHashing.hash(invoice("12000.50")).toHex())
                .isEqualTo("e3b2484d24cc9b3402861f33b76c2772050f0dfc83473a267af3aec2619ea001");
    }

    @Test
    void equalAmountsWithDifferentScaleHashTheSame() {
        assertThat(DocumentHashing.hash(invoice("12000.5"))).isEqualTo(DocumentHashing.hash(invoice("12000.500")));
        assertThat(DocumentHashing.hash(invoice("12000.51"))).isNotEqualTo(DocumentHashing.hash(invoice("12000.50")));
    }

    @Test
    void absentFieldsAreLeftOut() {
        var payment = new ReconDocument("B1", DocumentType.PAYMENT, "PAY-1", SourceParty.FINANCIER, null, "INV-1",
                null, new BigDecimal("10"), "CNY", null);
        assertThat(DocumentHashing.canonicalJson(payment)).isEqualTo(
                "{\"amount\":\"10.00\",\"batchNo\":\"B1\",\"currency\":\"CNY\",\"docNo\":\"PAY-1\","
                        + "\"docType\":\"PAYMENT\",\"invoiceNo\":\"INV-1\",\"sourceParty\":\"FINANCIER\"}");
    }

    @Test
    void sourcePartyIsPartOfTheHash() {
        var other = new ReconDocument("B20261209", DocumentType.INVOICE, "INV-0001", SourceParty.BUYER, "PO-0001",
                null, 120, new BigDecimal("12000.50"), "CNY", LocalDate.of(2026, 12, 9));
        assertThat(DocumentHashing.hash(other)).isNotEqualTo(DocumentHashing.hash(invoice("12000.50")));
    }

    @Test
    void businessKeyFollowsTheFixedPattern() {
        assertThat(DocumentHashing.businessKey(invoice("1")).value()).isEqualTo("recon:B20261209:INVOICE:INV-0001");
    }

    @Test
    void rejectsFieldsThatDoNotBelongToTheType() {
        assertThatThrownBy(() -> new ReconDocument("B1", DocumentType.RECEIPT, "GR-1", SourceParty.LOGISTICS, "PO-1",
                null, 5, new BigDecimal("1"), "CNY", null)).hasMessageContaining("amount must be absent");
        assertThatThrownBy(() -> new ReconDocument("B1", DocumentType.PAYMENT, "PAY-1", SourceParty.BUYER, null, null,
                null, new BigDecimal("1"), "CNY", null)).hasMessageContaining("invoiceNo is required");
        assertThatThrownBy(() -> new ReconDocument("B1", DocumentType.ORDER, "PO-1", SourceParty.BUYER, "PO-2", null,
                1, new BigDecimal("1"), "CNY", null)).hasMessageContaining("must equal its docNo");
    }

    @Test
    void rejectsBadIdentifiersAmountsAndQuantities() {
        assertThatThrownBy(() -> new ReconDocument("B:1", DocumentType.RECEIPT, "GR-1", SourceParty.LOGISTICS, "PO-1",
                null, 5, null, null, null)).hasMessageContaining("batchNo");
        assertThatThrownBy(() -> new ReconDocument("B1", DocumentType.RECEIPT, "x".repeat(41), SourceParty.LOGISTICS,
                "PO-1", null, 5, null, null, null)).hasMessageContaining("docNo");
        assertThatThrownBy(() -> invoice("0.001")).hasMessageContaining("at most 2 decimals");
        assertThatThrownBy(() -> invoice("-1")).hasMessageContaining("positive");
        assertThatThrownBy(() -> invoice("10000000000000000.00")).hasMessageContaining("at most");
        assertThatThrownBy(() -> new ReconDocument("B1", DocumentType.RECEIPT, "GR-1", SourceParty.LOGISTICS, "PO-1",
                null, 0, null, null, null)).hasMessageContaining("quantity");
        assertThatThrownBy(() -> new ReconDocument("B1", DocumentType.INVOICE, "I-1", SourceParty.SELLER, "PO-1",
                null, 1, BigDecimal.ONE, "cny", null)).hasMessageContaining("currency");
    }
}
