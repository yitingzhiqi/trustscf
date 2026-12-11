package io.github.yitingzhiqi.trustscf.scf.web;

import io.github.yitingzhiqi.trustscf.scf.order.GoodsReceipt;
import io.github.yitingzhiqi.trustscf.scf.order.OrderStatus;
import io.github.yitingzhiqi.trustscf.scf.order.PurchaseOrder;
import io.github.yitingzhiqi.trustscf.scf.receivable.Receivable;
import io.github.yitingzhiqi.trustscf.scf.receivable.ReceivableStatus;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;

/**
 * Response bodies. Ids are 64-bit snowflake numbers and travel as strings: JavaScript numbers lose
 * precision above 2^53.
 */
final class ScfViews {

    private ScfViews() {
    }

    record OrderView(String id, String orderNo, String batchNo, String buyerId, String supplierId, String sku, int quantity,
            BigDecimal unitPrice, String currency, int paymentTermDays, OrderStatus status, int version,
            Instant shippedAt, Instant createdAt, Instant updatedAt) {

        static OrderView of(PurchaseOrder o) {
            return new OrderView(String.valueOf(o.getId()), o.getOrderNo(), o.getBatchNo(), o.getBuyerId(), o.getSupplierId(),
                    o.getSku(), o.getQuantity(), o.getUnitPrice(), o.getCurrency(), o.getPaymentTermDays(),
                    o.getStatus(), o.getVersion(), o.getShippedAt(), o.getCreatedAt(), o.getUpdatedAt());
        }
    }

    record ReceiptView(String id, String orderId, int receivedQuantity, BigDecimal amount, Instant receivedAt,
            ReceivableView receivable) {

        static ReceiptView of(GoodsReceipt r, Receivable receivable) {
            return new ReceiptView(String.valueOf(r.getId()), String.valueOf(r.getOrderId()), r.getReceivedQuantity(),
                    r.getAmount(), r.getReceivedAt(), ReceivableView.of(receivable));
        }
    }

    record ReceivableView(String id, String receivableNo, String orderId, String creditorId, String debtorId,
            BigDecimal amount, String currency, LocalDate dueDate, ReceivableStatus status, int version,
            Instant createdAt, Instant updatedAt) {

        static ReceivableView of(Receivable r) {
            return new ReceivableView(String.valueOf(r.getId()), r.getReceivableNo(), String.valueOf(r.getOrderId()),
                    r.getCreditorId(), r.getDebtorId(), r.getAmount(), r.getCurrency(), r.getDueDate(), r.getStatus(),
                    r.getVersion(), r.getCreatedAt(), r.getUpdatedAt());
        }
    }
}
