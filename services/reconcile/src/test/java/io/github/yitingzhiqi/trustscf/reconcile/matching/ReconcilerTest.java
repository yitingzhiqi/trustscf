package io.github.yitingzhiqi.trustscf.reconcile.matching;

import static io.github.yitingzhiqi.trustscf.reconcile.Docs.invoice;
import static io.github.yitingzhiqi.trustscf.reconcile.Docs.order;
import static io.github.yitingzhiqi.trustscf.reconcile.Docs.payment;
import static io.github.yitingzhiqi.trustscf.reconcile.Docs.receipt;
import static io.github.yitingzhiqi.trustscf.reconcile.Docs.stored;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.yitingzhiqi.trustscf.reconcile.api.ReconDocument;
import io.github.yitingzhiqi.trustscf.reconcile.api.SourceParty;
import io.github.yitingzhiqi.trustscf.reconcile.document.StoredDocument;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

class ReconcilerTest {

    private final Reconciler reconciler = new Reconciler();

    /** A complete, consistent chain: order 100 x 10.00, received, invoiced and paid in full. */
    private static List<StoredDocument> clean(String n) {
        return Stream.of(order("PO-" + n, 100, "1000.00"), receipt("GR-" + n, "PO-" + n, 100),
                invoice("INV-" + n, "PO-" + n, 100, "1000.00"), payment("PAY-" + n, "INV-" + n, "1000.00"))
                .map(io.github.yitingzhiqi.trustscf.reconcile.Docs::stored).toList();
    }

    private List<Discrepancy> run(List<StoredDocument> docs) {
        return reconciler.reconcile(docs);
    }

    private static List<StoredDocument> without(List<StoredDocument> docs, String docNo) {
        return docs.stream().filter(s -> !s.document().docNo().equals(docNo)).toList();
    }

    private static List<StoredDocument> replace(List<StoredDocument> docs, String docNo, ReconDocument with) {
        var out = new ArrayList<>(without(docs, docNo));
        out.add(stored(with));
        return out;
    }

    private static List<String> sources(Discrepancy d) {
        return d.documents().stream().map(s -> s.document().sourceParty().name() + ":" + s.document().docNo())
                .toList();
    }

    @Test
    void consistentChainHasNoDiscrepancy() {
        assertThat(run(clean("1"))).isEmpty();
    }

    @Test
    void missingReceipt() {
        var found = run(without(clean("1"), "GR-1"));
        assertThat(found).singleElement().satisfies(d -> {
            assertThat(d.type()).isEqualTo(DiscrepancyType.MISSING_RECEIPT);
            assertThat(d.orderNo()).isEqualTo("PO-1");
            assertThat(sources(d)).containsExactly("BUYER:PO-1");
        });
    }

    @Test
    void missingInvoiceAlsoLeavesThePaymentOrphaned() {
        var found = run(without(clean("1"), "INV-1"));
        assertThat(found).extracting(Discrepancy::type)
                .containsExactly(DiscrepancyType.MISSING_INVOICE, DiscrepancyType.ORPHAN_DOCUMENT);
        assertThat(sources(found.get(1))).containsExactly("FINANCIER:PAY-1");
    }

    @Test
    void missingPayment() {
        var found = run(without(clean("1"), "PAY-1"));
        assertThat(found).singleElement().satisfies(d -> {
            assertThat(d.type()).isEqualTo(DiscrepancyType.MISSING_PAYMENT);
            assertThat(d.invoiceNo()).isEqualTo("INV-1");
            assertThat(sources(d)).containsExactly("SELLER:INV-1");
        });
    }

    @Test
    void receivedQuantityIsComparedAsTheSumOfReceipts() {
        var shortDelivery = run(replace(clean("1"), "GR-1", receipt("GR-1", "PO-1", 96)));
        assertThat(shortDelivery).singleElement().satisfies(d -> {
            assertThat(d.type()).isEqualTo(DiscrepancyType.RECEIPT_QUANTITY_MISMATCH);
            assertThat(d.quantityDiff()).isEqualTo(-4);
            assertThat(sources(d)).containsExactly("BUYER:PO-1", "LOGISTICS:GR-1");
        });
        var split = new ArrayList<>(replace(clean("1"), "GR-1", receipt("GR-1a", "PO-1", 60)));
        split.add(stored(receipt("GR-1b", "PO-1", 40)));
        assertThat(run(split)).isEmpty();
    }

    @Test
    void invoiceAmountDiffersFromOrder() {
        var found = run(replace(clean("1"), "INV-1", invoice("INV-1", "PO-1", 100, "1200.00")));
        // The payment still pays the order amount, so it no longer matches the invoice either.
        assertThat(found).extracting(Discrepancy::type)
                .containsExactly(DiscrepancyType.INVOICE_AMOUNT_MISMATCH, DiscrepancyType.PAYMENT_AMOUNT_MISMATCH);
        assertThat(found.getFirst().amountDiff()).isEqualByComparingTo("200.00");
        assertThat(found.getFirst().currency()).isEqualTo("CNY");
        assertThat(sources(found.getFirst())).containsExactly("BUYER:PO-1", "SELLER:INV-1");
        assertThat(found.get(1).amountDiff()).isEqualByComparingTo("-200.00");
    }

    @Test
    void invoiceQuantityDiffersFromOrder() {
        var found = run(replace(clean("1"), "INV-1", invoice("INV-1", "PO-1", 90, "1000.00")));
        assertThat(found).singleElement().satisfies(d -> {
            assertThat(d.type()).isEqualTo(DiscrepancyType.INVOICE_QUANTITY_MISMATCH);
            assertThat(d.quantityDiff()).isEqualTo(-10);
            assertThat(d.amountDiff()).isNull();
        });
    }

    @Test
    void paymentAmountDiffersFromInvoice() {
        var found = run(replace(clean("1"), "PAY-1", payment("PAY-1", "INV-1", "999.99")));
        assertThat(found).singleElement().satisfies(d -> {
            assertThat(d.type()).isEqualTo(DiscrepancyType.PAYMENT_AMOUNT_MISMATCH);
            assertThat(d.amountDiff()).isEqualByComparingTo("-0.01");
            assertThat(sources(d)).containsExactly("SELLER:INV-1", "FINANCIER:PAY-1");
        });
    }

    @Test
    void instalmentsThatAddUpAreFine() {
        var docs = new ArrayList<>(replace(clean("1"), "PAY-1", payment("PAY-1a", "INV-1", "600.00")));
        docs.add(stored(payment("PAY-1b", "INV-1", "400.00")));
        assertThat(run(docs)).isEmpty();
    }

    @Test
    void duplicatePaymentOverpays() {
        var docs = new ArrayList<>(clean("1"));
        docs.add(stored(payment("PAY-1-DUP", "INV-1", "1000.00")));
        assertThat(run(docs)).singleElement().satisfies(d -> {
            assertThat(d.type()).isEqualTo(DiscrepancyType.DUPLICATE_PAYMENT);
            assertThat(d.amountDiff()).isEqualByComparingTo("1000.00");
            assertThat(sources(d)).containsExactly("SELLER:INV-1", "FINANCIER:PAY-1", "FINANCIER:PAY-1-DUP");
        });
    }

    @Test
    void duplicateInvoiceIsReportedOnceAndNotComparedFurther() {
        var docs = new ArrayList<>(clean("1"));
        docs.add(stored(invoice("INV-1-DUP", "PO-1", 100, "1000.00")));
        var found = run(docs);
        // The duplicate invoice is itself unpaid, which is also worth knowing.
        assertThat(found).extracting(Discrepancy::type)
                .containsExactly(DiscrepancyType.DUPLICATE_INVOICE, DiscrepancyType.MISSING_PAYMENT);
        assertThat(found.getFirst().quantityDiff()).isEqualTo(100);
        assertThat(found.getFirst().amountDiff()).isEqualByComparingTo("1000.00");
    }

    @Test
    void currenciesAreNeverMixed() {
        var found = run(replace(clean("1"), "INV-1", invoice("INV-1", "PO-1", 100, "1000.00", "USD")));
        assertThat(found).extracting(Discrepancy::type)
                .containsExactly(DiscrepancyType.CURRENCY_MISMATCH, DiscrepancyType.CURRENCY_MISMATCH);
        assertThat(found).allSatisfy(d -> assertThat(d.amountDiff()).isNull());
    }

    @Test
    void conflictingVersionsAreReportedAndKeptOutOfOtherChecks() {
        var docs = new ArrayList<>(clean("1"));
        docs.add(stored(invoice("INV-1", "PO-1", 100, "1200.00")));
        var found = run(docs);
        assertThat(found).singleElement().satisfies(d -> {
            assertThat(d.type()).isEqualTo(DiscrepancyType.CONFLICTING_VERSIONS);
            assertThat(d.invoiceNo()).isEqualTo("INV-1");
            assertThat(d.documents()).hasSize(2).allSatisfy(s -> assertThat(s.document().docNo()).isEqualTo("INV-1"));
        });
    }

    @Test
    void disputedOrderSilencesItsChain() {
        var docs = new ArrayList<>(clean("1"));
        docs.add(stored(order("PO-1", 120, "1200.00")));
        assertThat(run(docs)).extracting(Discrepancy::type).containsExactly(DiscrepancyType.CONFLICTING_VERSIONS);
    }

    @Test
    void disputedOrderAlsoSilencesItsPayments() {
        var docs = new ArrayList<>(replace(clean("1"), "PAY-1", payment("PAY-1", "INV-1", "900.00")));
        docs.add(stored(order("PO-1", 120, "1200.00")));
        assertThat(run(docs)).extracting(Discrepancy::type).containsExactly(DiscrepancyType.CONFLICTING_VERSIONS);
    }

    @Test
    void quantitiesAreStillComparedAcrossACurrencyMismatch() {
        var found = run(replace(clean("1"), "INV-1", invoice("INV-1", "PO-1", 90, "1000.00", "USD")));
        assertThat(found).extracting(Discrepancy::type).containsExactly(DiscrepancyType.CURRENCY_MISMATCH,
                DiscrepancyType.INVOICE_QUANTITY_MISMATCH, DiscrepancyType.CURRENCY_MISMATCH);
        assertThat(found.get(1).quantityDiff()).isEqualTo(-10);
    }

    @Test
    void sameNumberFromAnotherPartyIsAConflictToo() {
        var docs = new ArrayList<>(clean("1"));
        docs.add(stored(new ReconDocument("B-TEST", io.github.yitingzhiqi.trustscf.reconcile.api.DocumentType.PAYMENT,
                "PAY-1", SourceParty.BUYER, null, "INV-1", null, new BigDecimal("1000.00"), "CNY", null)));
        var found = run(docs);
        assertThat(found).singleElement().satisfies(d -> {
            assertThat(d.type()).isEqualTo(DiscrepancyType.CONFLICTING_VERSIONS);
            assertThat(d.documents()).extracting(s -> s.document().sourceParty())
                    .containsExactlyInAnyOrder(SourceParty.FINANCIER, SourceParty.BUYER);
        });
    }

    @Test
    void receiptForAnUnknownOrderIsAnOrphan() {
        var docs = new ArrayList<>(clean("1"));
        docs.add(stored(receipt("GR-9", "PO-9", 5)));
        assertThat(run(docs)).singleElement().satisfies(d -> {
            assertThat(d.type()).isEqualTo(DiscrepancyType.ORPHAN_DOCUMENT);
            assertThat(d.orderNo()).isEqualTo("PO-9");
        });
    }

    @Test
    void resultDoesNotDependOnArrivalOrder() {
        var docs = new ArrayList<StoredDocument>();
        for (int i = 1; i <= 5; i++) {
            docs.addAll(clean(Integer.toString(i)));
        }
        docs = new ArrayList<>(without(docs, "GR-2"));
        docs = new ArrayList<>(replace(docs, "INV-3", invoice("INV-3", "PO-3", 100, "1100.00")));
        docs = new ArrayList<>(without(docs, "PAY-4"));
        var expected = run(docs);
        Collections.shuffle(docs, new Random(7));
        assertThat(run(docs)).isEqualTo(expected);
        assertThat(expected).extracting(Discrepancy::type).containsExactly(DiscrepancyType.MISSING_RECEIPT,
                DiscrepancyType.INVOICE_AMOUNT_MISMATCH, DiscrepancyType.PAYMENT_AMOUNT_MISMATCH,
                DiscrepancyType.MISSING_PAYMENT);
    }
}
