package io.github.yitingzhiqi.trustscf.scf.event;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.github.yitingzhiqi.trustscf.reconcile.api.DocumentHashing;
import io.github.yitingzhiqi.trustscf.reconcile.api.DocumentType;
import io.github.yitingzhiqi.trustscf.reconcile.api.ReconDocument;
import io.github.yitingzhiqi.trustscf.reconcile.api.SourceParty;
import io.github.yitingzhiqi.trustscf.scf.ScfProperties;
import io.github.yitingzhiqi.trustscf.scf.events.OrderEvent;
import io.github.yitingzhiqi.trustscf.scf.events.ReceivableStateChangedEvent;
import io.github.yitingzhiqi.trustscf.scf.order.GoodsReceipt;
import io.github.yitingzhiqi.trustscf.scf.order.OrderStatus;
import io.github.yitingzhiqi.trustscf.scf.order.PurchaseOrder;
import io.github.yitingzhiqi.trustscf.scf.order.PurchaseOrderMapper;
import io.github.yitingzhiqi.trustscf.scf.outbox.LedgerOutboxRepository;
import io.github.yitingzhiqi.trustscf.scf.receivable.Receivable;
import io.github.yitingzhiqi.trustscf.scf.receivable.ReceivableStatus;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.json.JsonMapper;

class BusinessEventsTest {

    private static final Instant NOW = Instant.parse("2026-12-11T08:00:00Z");

    private final EventOutboxRepository events = mock(EventOutboxRepository.class);
    private final LedgerOutboxRepository ledger = mock(LedgerOutboxRepository.class);
    private final PurchaseOrderMapper orders = mock(PurchaseOrderMapper.class);
    private final JsonMapper json = JsonMapper.builder().build();
    private final BusinessEvents business = new BusinessEvents(events, ledger, orders, json, properties("ci"));

    static ScfProperties properties(String env) {
        return new ScfProperties(null, null, null, new ScfProperties.Events(true, env, Duration.ofSeconds(1), 50,
                Duration.ofSeconds(60), Duration.ofSeconds(15), Duration.ofSeconds(2), Duration.ofMinutes(5)));
    }

    private static PurchaseOrder order(String batchNo, OrderStatus status) {
        var o = new PurchaseOrder();
        o.setId(42L);
        o.setOrderNo("PO-42");
        o.setBatchNo(batchNo);
        o.setBuyerId("BUYER-0001");
        o.setSupplierId("SUPPLIER-0001");
        o.setSku("FRUIT-CHERRY-5KG");
        o.setQuantity(1200);
        o.setUnitPrice(new BigDecimal("86.50"));
        o.setCurrency("CNY");
        o.setStatus(status);
        return o;
    }

    private OrderEvent storedOrderEvent(String topic) {
        var payload = ArgumentCaptor.forClass(String.class);
        verify(events).insert(anyString(), eq(topic), eq("PO-42"), payload.capture(), eq(NOW));
        return json.readValue(payload.getValue(), OrderEvent.class);
    }

    @Test
    void placedOrderWithABatchQueuesTheEventAndAnchorsTheOrderDocument() {
        business.orderPlaced(order("BATCH-00000", OrderStatus.PLACED), NOW);

        OrderEvent event = storedOrderEvent("ci.trustscf.scf.order-events");
        assertThat(event.type()).isEqualTo(OrderEvent.Type.ORDER_PLACED);
        assertThat(event.eventId()).startsWith("EVT-");
        assertThat(event.batchNo()).isEqualTo("BATCH-00000");
        assertThat(event.orderAmount()).isEqualByComparingTo("103800.00");
        assertThat(event.occurredAt()).isEqualTo(NOW);

        var expected = new ReconDocument("BATCH-00000", DocumentType.ORDER, "PO-42", SourceParty.BUYER, "PO-42", null,
                1200, new BigDecimal("103800.00"), "CNY", LocalDate.of(2026, 12, 11));
        verify(ledger).insertAnchor("recon:BATCH-00000:ORDER:PO-42", DocumentHashing.canonicalJson(expected), NOW);
    }

    @Test
    void anOrderWithoutBatchIsAnnouncedButNothingIsAnchored() {
        business.orderPlaced(order(null, OrderStatus.PLACED), NOW);

        assertThat(storedOrderEvent("ci.trustscf.scf.order-events").batchNo()).isNull();
        verify(ledger, never()).insertAnchor(anyString(), anyString(), any());
    }

    @Test
    void shipmentIsAnnouncedWithoutADocument() {
        business.orderShipped(order("BATCH-00000", OrderStatus.SHIPPED), NOW);

        assertThat(storedOrderEvent("ci.trustscf.scf.order-events").type()).isEqualTo(OrderEvent.Type.ORDER_SHIPPED);
        verify(ledger, never()).insertAnchor(anyString(), anyString(), any());
    }

    @Test
    void receiptCarriesReceiptAndReceivableAndAnchorsTheReceiptDocument() {
        var receipt = new GoodsReceipt();
        receipt.setId(77L);
        receipt.setReceivedQuantity(1150);
        receipt.setAmount(new BigDecimal("99475.00"));
        var receivable = new Receivable();
        receivable.setId(88L);
        receivable.setReceivableNo("RCV-88");

        business.goodsReceived(order("BATCH-00000", OrderStatus.RECEIVED), receipt, receivable, NOW);

        OrderEvent event = storedOrderEvent("ci.trustscf.scf.order-events");
        assertThat(event.receipt()).isEqualTo(new OrderEvent.Receipt("77", "GR-77", 1150, new BigDecimal("99475.00"),
                "88", "RCV-88"));
        var expected = new ReconDocument("BATCH-00000", DocumentType.RECEIPT, "GR-77", SourceParty.BUYER, "PO-42",
                null, 1150, null, null, LocalDate.of(2026, 12, 11));
        verify(ledger).insertAnchor("recon:BATCH-00000:RECEIPT:GR-77", DocumentHashing.canonicalJson(expected), NOW);
    }

    @Test
    void receivableChangeCarriesItsOrdersBatchAndBothStates() {
        when(orders.selectById(42L)).thenReturn(order("BATCH-00000", OrderStatus.RECEIVED));
        var r = new Receivable();
        r.setId(88L);
        r.setReceivableNo("RCV-88");
        r.setOrderId(42L);
        r.setCreditorId("SUPPLIER-0001");
        r.setDebtorId("BUYER-0001");
        r.setAmount(new BigDecimal("99475.00"));
        r.setCurrency("CNY");
        r.setDueDate(LocalDate.of(2027, 3, 11));
        r.setStatus(ReceivableStatus.CONFIRMED);

        business.receivableChanged(r, ReceivableStatus.CREATED, NOW);

        var payload = ArgumentCaptor.forClass(String.class);
        verify(events).insert(anyString(), eq("ci.trustscf.scf.receivable-state-changed"), eq("RCV-88"),
                payload.capture(), eq(NOW));
        var event = json.readValue(payload.getValue(), ReceivableStateChangedEvent.class);
        assertThat(event.orderNo()).isEqualTo("PO-42");
        assertThat(event.batchNo()).isEqualTo("BATCH-00000");
        assertThat(event.fromStatus()).isEqualTo("CREATED");
        assertThat(event.toStatus()).isEqualTo("CONFIRMED");
        assertThat(event.dueDate()).isEqualTo(LocalDate.of(2027, 3, 11));
        // Payload uses ISO text for times and dates, never epoch numbers.
        assertThat(payload.getValue()).contains("\"occurredAt\":\"2026-12-11T08:00:00Z\"", "\"dueDate\":\"2027-03-11\"");
    }

    @Test
    void aNewReceivableHasNoPreviousState() {
        var r = new Receivable();
        r.setId(88L);
        r.setReceivableNo("RCV-88");
        r.setOrderId(42L);
        r.setStatus(ReceivableStatus.CREATED);

        business.receivableChanged(r, null, NOW);

        var payload = ArgumentCaptor.forClass(String.class);
        verify(events).insert(anyString(), anyString(), eq("RCV-88"), payload.capture(), eq(NOW));
        assertThat(json.readValue(payload.getValue(), ReceivableStateChangedEvent.class).fromStatus()).isNull();
    }
}
