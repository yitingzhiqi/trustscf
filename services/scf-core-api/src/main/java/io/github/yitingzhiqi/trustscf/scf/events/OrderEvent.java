package io.github.yitingzhiqi.trustscf.scf.events;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Objects;

/**
 * Something happened to a purchase order (topic {@link ScfTopics#ORDER_EVENTS}, key {@code orderNo}).
 * Every event repeats the whole order, so a consumer never needs an earlier event to make sense of one.
 *
 * @param schemaVersion payload version, {@value #SCHEMA_VERSION}; a consumer skips versions it does not know
 * @param eventId unique per event; consumers deduplicate redeliveries by it
 * @param occurredAt when the change was committed in scf-core
 * @param batchNo shipment batch ({@link BatchNumbers}), or null when the order has none
 * @param orderAmount quantity × unit price
 * @param status order status after the change ({@code PLACED}, {@code SHIPPED}, {@code RECEIVED},
 *     {@code CANCELLED})
 * @param receipt the goods receipt, only on {@link Type#GOODS_RECEIVED}
 */
public record OrderEvent(
        int schemaVersion,
        String eventId,
        Type type,
        Instant occurredAt,
        String orderId,
        String orderNo,
        String batchNo,
        String buyerId,
        String supplierId,
        String sku,
        int quantity,
        BigDecimal unitPrice,
        BigDecimal orderAmount,
        String currency,
        String status,
        Receipt receipt) {

    public static final int SCHEMA_VERSION = 1;

    public enum Type {
        ORDER_PLACED, ORDER_SHIPPED, GOODS_RECEIVED, ORDER_CANCELLED
    }

    /** The goods receipt and the receivable it created. */
    public record Receipt(String receiptId, String receiptNo, int receivedQuantity, BigDecimal amount,
            String receivableId, String receivableNo) {

        public Receipt {
            Objects.requireNonNull(receiptNo, "receiptNo");
            Objects.requireNonNull(amount, "amount");
        }
    }

    public OrderEvent {
        Objects.requireNonNull(eventId, "eventId");
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(occurredAt, "occurredAt");
        Objects.requireNonNull(orderNo, "orderNo");
        Objects.requireNonNull(orderAmount, "orderAmount");
        Objects.requireNonNull(currency, "currency");
        if (batchNo != null && !BatchNumbers.isValid(batchNo)) {
            throw new IllegalArgumentException("batchNo must match " + BatchNumbers.PATTERN);
        }
        if ((type == Type.GOODS_RECEIVED) != (receipt != null)) {
            throw new IllegalArgumentException("receipt is present exactly on GOODS_RECEIVED, type was " + type);
        }
    }
}
