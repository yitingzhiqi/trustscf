package io.github.yitingzhiqi.trustscf.scf.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.github.yitingzhiqi.trustscf.common.core.error.BusinessException;
import io.github.yitingzhiqi.trustscf.scf.CommandsRunInline;
import io.github.yitingzhiqi.trustscf.scf.MutableClock;
import io.github.yitingzhiqi.trustscf.scf.ScfErrorCode;
import io.github.yitingzhiqi.trustscf.scf.event.BusinessEvents;
import io.github.yitingzhiqi.trustscf.scf.receivable.Receivable;
import io.github.yitingzhiqi.trustscf.scf.receivable.ReceivableService;
import java.math.BigDecimal;
import java.time.LocalDate;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

class OrderServiceTest {

    private final PurchaseOrderMapper orders = mock(PurchaseOrderMapper.class);
    private final GoodsReceiptMapper receipts = mock(GoodsReceiptMapper.class);
    private final ReceivableService receivables = mock(ReceivableService.class);
    private final MutableClock clock = new MutableClock();
    private final BusinessEvents events = mock(BusinessEvents.class);
    private final OrderService service = new OrderService(orders, receipts, receivables, CommandsRunInline.create(),
            events, clock);

    private PurchaseOrder stored(OrderStatus status) {
        var o = new PurchaseOrder();
        o.setId(1L);
        o.setOrderNo("PO-1");
        o.setBuyerId("BUYER-1");
        o.setSupplierId("SUPPLIER-1");
        o.setQuantity(100);
        o.setUnitPrice(new BigDecimal("12.50"));
        o.setCurrency("CNY");
        o.setPaymentTermDays(30);
        o.setStatus(status);
        o.setVersion(1);
        when(orders.selectById(1L)).thenReturn(o);
        when(orders.updateById(any(PurchaseOrder.class))).thenReturn(1);
        return o;
    }

    @Test
    void placeStoresAPlacedOrder() {
        var result = service.place("req-1", new OrderService.PlaceOrder("BUYER-1", "SUPPLIER-1", "SKU-1", 10,
                new BigDecimal("1.00"), "CNY", 30, null));

        var inserted = ArgumentCaptor.forClass(PurchaseOrder.class);
        verify(orders).insert(inserted.capture());
        assertThat(inserted.getValue().getId()).isEqualTo(result.id());
        assertThat(inserted.getValue().getOrderNo()).isEqualTo("PO-" + result.id());
        assertThat(inserted.getValue().getStatus()).isEqualTo(OrderStatus.PLACED);
        assertThat(inserted.getValue().getBatchNo()).isNull();
        verify(events).orderPlaced(inserted.getValue(), clock.instant());
    }

    @Test
    void placeKeepsTheBatchNumberAndTheEventCarriesIt() {
        service.place("req-1", new OrderService.PlaceOrder("BUYER-1", "SUPPLIER-1", "SKU-1", 10,
                new BigDecimal("1.00"), "CNY", 30, "BATCH-00000"));

        var inserted = ArgumentCaptor.forClass(PurchaseOrder.class);
        verify(orders).insert(inserted.capture());
        assertThat(inserted.getValue().getBatchNo()).isEqualTo("BATCH-00000");
        verify(events).orderPlaced(inserted.getValue(), clock.instant());
    }

    @Test
    void orderTotalMustFitTheAmountColumns() {
        // The API allows quantity 1,000,000 and a 12-digit price; their product would overflow DECIMAL(18,2).
        assertThatThrownBy(() -> service.place("req-1", new OrderService.PlaceOrder("BUYER-1", "SUPPLIER-1", "SKU-1",
                1_000_000, new BigDecimal("999999999999.99"), "CNY", 30, null)))
                .extracting(e -> ((BusinessException) e).errorCode()).isEqualTo(ScfErrorCode.AMOUNT_OUT_OF_RANGE);
        verify(orders, never()).insert(any(PurchaseOrder.class));
        verify(events, never()).orderPlaced(any(), any());

        // A large total that still fits (9,999,999,999,999,900.00) is accepted.
        service.place("req-2", new OrderService.PlaceOrder("BUYER-1", "SUPPLIER-1", "SKU-1", 10_000,
                new BigDecimal("999999999999.99"), "CNY", 30, null));
        verify(orders).insert(any(PurchaseOrder.class));
    }

    @Test
    void receiveCreatesReceiptAndReceivableForWhatWasReceived() {
        PurchaseOrder order = stored(OrderStatus.SHIPPED);

        service.receive("req-1", 1, 80);

        assertThat(order.getStatus()).isEqualTo(OrderStatus.RECEIVED);
        var receipt = ArgumentCaptor.forClass(GoodsReceipt.class);
        verify(receipts).insert(receipt.capture());
        assertThat(receipt.getValue().getAmount()).isEqualByComparingTo("1000.00");
        var receivable = ArgumentCaptor.forClass(Receivable.class);
        verify(receivables).create(receivable.capture());
        assertThat(receivable.getValue().getAmount()).isEqualByComparingTo("1000.00");
        assertThat(receivable.getValue().getCreditorId()).isEqualTo("SUPPLIER-1");
        assertThat(receivable.getValue().getDebtorId()).isEqualTo("BUYER-1");
        assertThat(receivable.getValue().getReceiptId()).isEqualTo(receipt.getValue().getId());
        assertThat(receivable.getValue().getDueDate()).isEqualTo(LocalDate.of(2026, 12, 9).plusDays(30));
        verify(events).goodsReceived(order, receipt.getValue(), receivable.getValue(), clock.instant());
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1, 101})
    void receivedQuantityMustFitTheOrder(int quantity) {
        stored(OrderStatus.SHIPPED);

        assertThatThrownBy(() -> service.receive("req-1", 1, quantity))
                .extracting(e -> ((BusinessException) e).errorCode()).isEqualTo(ScfErrorCode.INVALID_QUANTITY);
        verify(receivables, never()).create(any());
    }

    @Test
    void cannotReceiveAnOrderThatWasNotShipped() {
        stored(OrderStatus.PLACED);

        assertThatThrownBy(() -> service.receive("req-1", 1, 10))
                .extracting(e -> ((BusinessException) e).errorCode()).isEqualTo(ScfErrorCode.ILLEGAL_TRANSITION);
        verify(receivables, never()).create(any());
    }

    @Test
    void lostOptimisticLockOnTheOrderStopsTheReceipt() {
        stored(OrderStatus.SHIPPED);
        when(orders.updateById(any(PurchaseOrder.class))).thenReturn(0);

        assertThatThrownBy(() -> service.receive("req-1", 1, 10))
                .extracting(e -> ((BusinessException) e).errorCode()).isEqualTo(ScfErrorCode.CONCURRENT_UPDATE);
        verify(receivables, never()).create(any());
        verify(events, never()).goodsReceived(any(), any(), any(), any());
    }

    @Test
    void shipAndCancel() {
        PurchaseOrder order = stored(OrderStatus.PLACED);

        service.ship("req-1", 1);
        assertThat(order.getStatus()).isEqualTo(OrderStatus.SHIPPED);
        assertThat(order.getShippedAt()).isEqualTo(clock.instant());
        verify(events).orderShipped(order, clock.instant());

        service.cancel("req-2", 1);
        assertThat(order.getStatus()).isEqualTo(OrderStatus.CANCELLED);
        verify(events).orderCancelled(order, clock.instant());
    }

    @Test
    void anIllegalTransitionRecordsNoEvent() {
        stored(OrderStatus.RECEIVED);

        assertThatThrownBy(() -> service.cancel("req-1", 1))
                .extracting(e -> ((BusinessException) e).errorCode()).isEqualTo(ScfErrorCode.ILLEGAL_TRANSITION);
        verify(events, never()).orderCancelled(any(), any());
    }

    @Test
    void unknownOrder() {
        assertThatThrownBy(() -> service.ship("req-1", 404))
                .extracting(e -> ((BusinessException) e).errorCode()).isEqualTo(ScfErrorCode.ORDER_NOT_FOUND);
    }
}
