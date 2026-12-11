package io.github.yitingzhiqi.trustscf.scf.events;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

import io.github.yitingzhiqi.trustscf.reconcile.api.DocumentHashing;
import io.github.yitingzhiqi.trustscf.reconcile.api.DocumentType;
import io.github.yitingzhiqi.trustscf.reconcile.api.ReconDocument;
import io.github.yitingzhiqi.trustscf.reconcile.api.SourceParty;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import org.junit.jupiter.api.Test;

class OrderEventDocumentsTest {

    // The issue date is the UTC day: one millisecond before midnight UTC is still the 11th.
    private static final Instant LATE_EVENING_UTC = Instant.parse("2026-12-11T23:59:59.999Z");

    static OrderEvent event(OrderEvent.Type type, String batchNo) {
        OrderEvent.Receipt receipt = type == OrderEvent.Type.GOODS_RECEIVED
                ? new OrderEvent.Receipt("77", "GR-77", 1150, new BigDecimal("99475.00"), "88", "RCV-88")
                : null;
        return new OrderEvent(OrderEvent.SCHEMA_VERSION, "EVT-1", type, LATE_EVENING_UTC, "42", "PO-42", batchNo,
                "BUYER-0001", "SUPPLIER-0001", "FRUIT-CHERRY-5KG", 1200, new BigDecimal("86.50"),
                new BigDecimal("103800.00"), "CNY", "PLACED", receipt);
    }

    @Test
    void placedOrderBecomesTheBuyersOrderDocument() {
        ReconDocument d = OrderEventDocuments.toDocument(event(OrderEvent.Type.ORDER_PLACED, "BATCH-00000")).orElseThrow();

        assertThat(d).isEqualTo(new ReconDocument("BATCH-00000", DocumentType.ORDER, "PO-42", SourceParty.BUYER,
                "PO-42", null, 1200, new BigDecimal("103800.00"), "CNY", LocalDate.of(2026, 12, 11)));
        assertThat(d.businessKey()).isEqualTo("recon:BATCH-00000:ORDER:PO-42");
    }

    @Test
    void receiptBecomesAReceiptDocumentWithoutAmount() {
        ReconDocument d = OrderEventDocuments.toDocument(event(OrderEvent.Type.GOODS_RECEIVED, "BATCH-00000"))
                .orElseThrow();

        assertThat(d).isEqualTo(new ReconDocument("BATCH-00000", DocumentType.RECEIPT, "GR-77", SourceParty.BUYER,
                "PO-42", null, 1150, null, null, LocalDate.of(2026, 12, 11)));
    }

    @Test
    void theSameEventAlwaysHashesTheSame() {
        // A redelivered event must map to the document scf-core anchored, byte for byte.
        var first = OrderEventDocuments.toDocument(event(OrderEvent.Type.ORDER_PLACED, "B1")).orElseThrow();
        var again = OrderEventDocuments.toDocument(event(OrderEvent.Type.ORDER_PLACED, "B1")).orElseThrow();
        assertThat(DocumentHashing.hash(again)).isEqualTo(DocumentHashing.hash(first));
        assertThat(DocumentHashing.canonicalJson(first)).isEqualTo("{\"amount\":\"103800.00\",\"batchNo\":\"B1\","
                + "\"currency\":\"CNY\",\"docNo\":\"PO-42\",\"docType\":\"ORDER\",\"issuedOn\":\"2026-12-11\","
                + "\"orderNo\":\"PO-42\",\"quantity\":1200,\"sourceParty\":\"BUYER\"}");
    }

    @Test
    void noDocumentWithoutBatchOrForOtherEvents() {
        assertThat(OrderEventDocuments.toDocument(event(OrderEvent.Type.ORDER_PLACED, null))).isEmpty();
        assertThat(OrderEventDocuments.toDocument(event(OrderEvent.Type.GOODS_RECEIVED, null))).isEmpty();
        assertThat(OrderEventDocuments.toDocument(event(OrderEvent.Type.ORDER_SHIPPED, "B1"))).isEmpty();
        assertThat(OrderEventDocuments.toDocument(event(OrderEvent.Type.ORDER_CANCELLED, "B1"))).isEmpty();
    }

    @Test
    void eventRejectsAnInvalidBatchOrAMisplacedReceipt() {
        assertThatIllegalArgumentException().isThrownBy(() -> event(OrderEvent.Type.ORDER_PLACED, "BATCH:1"));
        assertThatIllegalArgumentException().isThrownBy(() -> event(OrderEvent.Type.ORDER_PLACED, "B".repeat(41)));
        var receipt = new OrderEvent.Receipt("1", "GR-1", 1, BigDecimal.ONE, "2", "RCV-2");
        assertThatIllegalArgumentException().isThrownBy(() -> new OrderEvent(1, "E", OrderEvent.Type.ORDER_PLACED,
                Instant.EPOCH, "1", "PO-1", null, "B", "S", "K", 1, BigDecimal.ONE, BigDecimal.ONE, "CNY", "PLACED",
                receipt));
        assertThatIllegalArgumentException().isThrownBy(() -> new OrderEvent(1, "E", OrderEvent.Type.GOODS_RECEIVED,
                Instant.EPOCH, "1", "PO-1", null, "B", "S", "K", 1, BigDecimal.ONE, BigDecimal.ONE, "CNY", "RECEIVED",
                null));
        assertThatNullPointerException().isThrownBy(() -> new OrderEvent(1, null, OrderEvent.Type.ORDER_PLACED,
                Instant.EPOCH, "1", "PO-1", null, "B", "S", "K", 1, BigDecimal.ONE, BigDecimal.ONE, "CNY", "PLACED",
                null));
    }

    @Test
    void batchNumbersAreTheIntersectionOfIotAndReconcileIds() {
        assertThat(BatchNumbers.isValid("BATCH-00000")).isTrue();
        assertThat(BatchNumbers.isValid("b_1")).isTrue();
        assertThat(BatchNumbers.isValid("B".repeat(40))).isTrue();
        assertThat(BatchNumbers.isValid("B".repeat(41))).isFalse(); // reconcile ids stop at 40
        assertThat(BatchNumbers.isValid("B.1")).isFalse(); // IoT batch ids have no dot
        assertThat(BatchNumbers.isValid("-B")).isFalse();
        assertThat(BatchNumbers.isValid("B:1")).isFalse();
        assertThat(BatchNumbers.isValid("")).isFalse();
        assertThat(BatchNumbers.isValid(null)).isFalse();
    }

    @Test
    void topicsCarryTheEnvironment() {
        assertThat(ScfTopics.forEnv("dev", ScfTopics.ORDER_EVENTS)).isEqualTo("dev.trustscf.scf.order-events");
        assertThatIllegalArgumentException().isThrownBy(() -> ScfTopics.forEnv("Dev", ScfTopics.ORDER_EVENTS));
        assertThatIllegalArgumentException().isThrownBy(() -> ScfTopics.forEnv("", ScfTopics.ORDER_EVENTS));
        assertThatIllegalArgumentException().isThrownBy(() -> ScfTopics.forEnv(null, ScfTopics.ORDER_EVENTS));
    }
}
