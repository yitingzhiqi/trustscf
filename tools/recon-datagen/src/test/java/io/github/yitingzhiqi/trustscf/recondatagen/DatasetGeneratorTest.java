package io.github.yitingzhiqi.trustscf.recondatagen;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.yitingzhiqi.trustscf.reconcile.api.DocumentHashing;
import io.github.yitingzhiqi.trustscf.reconcile.api.DocumentType;
import io.github.yitingzhiqi.trustscf.reconcile.api.ReconDocument;
import io.github.yitingzhiqi.trustscf.reconcile.api.SourceParty;
import java.time.LocalDate;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class DatasetGeneratorTest {

    private static final LocalDate DATE = LocalDate.of(2026, 12, 9);

    private static List<ReconDocument> originals(int orders) {
        return DatasetGenerator.originals("B1", orders, 42, DATE);
    }

    @Test
    void everyChainIsConsistentAndEveryDocumentNamesItsSource() {
        var docs = originals(3);
        assertThat(docs).hasSize(12);
        assertThat(docs).filteredOn(d -> d.docType() == DocumentType.ORDER)
                .allSatisfy(d -> assertThat(d.sourceParty()).isEqualTo(SourceParty.BUYER));
        assertThat(docs).filteredOn(d -> d.docType() == DocumentType.RECEIPT)
                .allSatisfy(d -> assertThat(d.sourceParty()).isEqualTo(SourceParty.LOGISTICS));
        assertThat(docs).filteredOn(d -> d.docType() == DocumentType.INVOICE)
                .allSatisfy(d -> assertThat(d.sourceParty()).isEqualTo(SourceParty.SELLER));
        assertThat(docs).filteredOn(d -> d.docType() == DocumentType.PAYMENT)
                .allSatisfy(d -> assertThat(d.sourceParty()).isEqualTo(SourceParty.FINANCIER));
        ReconDocument order = docs.get(0);
        assertThat(docs.get(1).quantity()).isEqualTo(order.quantity());
        assertThat(docs.get(2).amount()).isEqualTo(order.amount());
        assertThat(docs.get(3).amount()).isEqualTo(order.amount());
        assertThat(docs.get(3).invoiceNo()).isEqualTo(docs.get(2).docNo());
    }

    @Test
    void sameSeedSameDocumentsSoReanchoringIsANoOp() {
        assertThat(originals(5)).isEqualTo(originals(5));
        assertThat(DatasetGenerator.originals("B1", 5, 43, DATE)).isNotEqualTo(originals(5));
    }

    @Test
    void eachInjectionChangesOneChainAsDescribed() {
        var originals = originals(Injection.values().length);
        var counts = new EnumMap<Injection, Integer>(Injection.class);
        for (Injection i : Injection.values()) {
            counts.put(i, 1);
        }
        var injected = DatasetGenerator.inject(originals, counts, 42);

        assertThat(injected.manifest()).extracting(DatasetGenerator.Applied::orderNo).doesNotHaveDuplicates();
        for (var applied : injected.manifest()) {
            String n = applied.orderNo().substring(3);
            var docs = injected.documents();
            switch (applied.injection()) {
                case MISSING_RECEIPT -> assertThat(count(docs, "GR-" + n)).isZero();
                case MISSING_INVOICE -> assertThat(count(docs, "INV-" + n)).isZero();
                case MISSING_PAYMENT -> assertThat(count(docs, "PAY-" + n)).isZero();
                case RECEIPT_QUANTITY -> assertThat(only(docs, "GR-" + n).quantity())
                        .isLessThan(only(originals, "GR-" + n).quantity());
                case INVOICE_QUANTITY -> assertThat(only(docs, "INV-" + n).quantity())
                        .isEqualTo(only(originals, "INV-" + n).quantity() + 10);
                case INVOICE_AMOUNT -> assertThat(only(docs, "INV-" + n).amount())
                        .isGreaterThan(only(originals, "INV-" + n).amount());
                case PAYMENT_AMOUNT -> assertThat(only(docs, "PAY-" + n).amount())
                        .isLessThan(only(originals, "PAY-" + n).amount());
                case DUPLICATE_INVOICE -> assertThat(only(docs, "INV-" + n + "-D").amount())
                        .isEqualTo(only(originals, "INV-" + n).amount());
                case DUPLICATE_PAYMENT -> assertThat(count(docs, "PAY-" + n + "-D")).isEqualTo(1);
                case CONFLICTING_VERSION -> {
                    assertThat(count(docs, "INV-" + n)).isEqualTo(2);
                    assertThat(docs).contains(only(originals, "INV-" + n));
                }
            }
            assertThat(applied.expected()).isEqualTo(applied.injection().expected());
        }
    }

    @Test
    void tamperedDocumentsNoLongerHashLikeTheirAnchoredOriginal() {
        var originals = originals(1);
        var injected = DatasetGenerator.inject(originals, Map.of(Injection.INVOICE_AMOUNT, 1), 1);
        assertThat(DocumentHashing.hash(only(injected.documents(), "INV-0001")))
                .isNotEqualTo(DocumentHashing.hash(only(originals, "INV-0001")));
        assertThat(DocumentHashing.hash(only(injected.documents(), "PO-0001")))
                .isEqualTo(DocumentHashing.hash(only(originals, "PO-0001")));
    }

    @Test
    void injectingIntoACopyLeavesTheOriginalsUntouched() {
        var originals = originals(2);
        DatasetGenerator.inject(originals, Map.of(Injection.MISSING_RECEIPT, 2), 1);
        assertThat(originals).hasSize(8);
    }

    @Test
    void moreInjectionsThanChainsIsRejected() {
        assertThatThrownBy(() -> DatasetGenerator.inject(originals(1), Map.of(Injection.MISSING_RECEIPT, 2), 1))
                .hasMessageContaining("2 injections need as many orders");
    }

    private static long count(List<ReconDocument> docs, String docNo) {
        return docs.stream().filter(d -> d.docNo().equals(docNo)).count();
    }

    private static ReconDocument only(List<ReconDocument> docs, String docNo) {
        return docs.stream().filter(d -> d.docNo().equals(docNo)).reduce((a, b) -> {
            throw new AssertionError("more than one " + docNo);
        }).orElseThrow();
    }
}
