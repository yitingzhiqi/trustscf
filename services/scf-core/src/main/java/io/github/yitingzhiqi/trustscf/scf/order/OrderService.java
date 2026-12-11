package io.github.yitingzhiqi.trustscf.scf.order;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import io.github.yitingzhiqi.trustscf.common.core.error.BusinessException;
import io.github.yitingzhiqi.trustscf.scf.ScfErrorCode;
import io.github.yitingzhiqi.trustscf.scf.command.CommandExecutor;
import io.github.yitingzhiqi.trustscf.scf.command.CommandLog;
import io.github.yitingzhiqi.trustscf.scf.event.BusinessEvents;
import io.github.yitingzhiqi.trustscf.scf.receivable.Receivable;
import io.github.yitingzhiqi.trustscf.scf.receivable.ReceivableService;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Optional;
import org.springframework.stereotype.Service;

/** Order commands: place, ship, receive (which creates the receivable) and cancel. */
@Service
public class OrderService {

    static final String PLACE = "ORDER_PLACE";
    static final String SHIP = "ORDER_SHIP";
    static final String RECEIVE = "ORDER_RECEIVE";
    static final String CANCEL = "ORDER_CANCEL";

    /** Parameters of a new order. Amounts are exact decimals. */
    public record PlaceOrder(String buyerId, String supplierId, String sku, int quantity, BigDecimal unitPrice,
            String currency, int paymentTermDays, String batchNo) {
    }

    /**
     * Largest value of the DECIMAL(18,2) amount columns of goods_receipt and receivable. A receipt can
     * never exceed the order total, so checking the total when the order is placed is enough.
     */
    static final BigDecimal MAX_AMOUNT = new BigDecimal("9999999999999999.99");

    private final PurchaseOrderMapper orders;
    private final GoodsReceiptMapper receipts;
    private final ReceivableService receivables;
    private final CommandExecutor commands;
    private final BusinessEvents events;
    private final Clock clock;

    OrderService(PurchaseOrderMapper orders, GoodsReceiptMapper receipts, ReceivableService receivables,
            CommandExecutor commands, BusinessEvents events, Clock clock) {
        this.orders = orders;
        this.receipts = receipts;
        this.receivables = receivables;
        this.commands = commands;
        this.events = events;
        this.clock = clock;
    }

    public CommandExecutor.Result place(String requestId, PlaceOrder cmd) {
        if (cmd.unitPrice().multiply(BigDecimal.valueOf(cmd.quantity())).compareTo(MAX_AMOUNT) > 0) {
            throw new BusinessException(ScfErrorCode.AMOUNT_OUT_OF_RANGE);
        }
        // The id is assigned before the transaction so the command log can name it up front.
        long id = IdWorker.getId();
        Object[] parts = {cmd.buyerId(), cmd.supplierId(), cmd.sku(), cmd.quantity(),
                cmd.unitPrice().stripTrailingZeros().toPlainString(), cmd.currency(), cmd.paymentTermDays()};
        if (cmd.batchNo() != null) {
            // Only when present, so requests logged before T111 keep their fingerprint.
            parts = Arrays.copyOf(parts, parts.length + 1);
            parts[parts.length - 1] = "batch=" + cmd.batchNo();
        }
        String fingerprint = CommandLog.fingerprint(PLACE, parts);
        return commands.execute(requestId, PLACE, id, fingerprint, () -> {
            Instant now = clock.instant();
            var order = new PurchaseOrder();
            order.setId(id);
            order.setOrderNo("PO-" + id);
            order.setBatchNo(cmd.batchNo());
            order.setBuyerId(cmd.buyerId());
            order.setSupplierId(cmd.supplierId());
            order.setSku(cmd.sku());
            order.setQuantity(cmd.quantity());
            order.setUnitPrice(cmd.unitPrice());
            order.setCurrency(cmd.currency());
            order.setPaymentTermDays(cmd.paymentTermDays());
            order.setStatus(OrderStatus.PLACED);
            order.setVersion(0);
            order.setCreatedAt(now);
            order.setUpdatedAt(now);
            orders.insert(order);
            events.orderPlaced(order, now);
        });
    }

    public CommandExecutor.Result ship(String requestId, long id) {
        return commands.execute(requestId, SHIP, id, CommandLog.fingerprint(SHIP, id), () -> {
            PurchaseOrder order = find(id);
            order.setShippedAt(clock.instant());
            move(order, OrderStatus.SHIPPED);
            events.orderShipped(order, order.getUpdatedAt());
        });
    }

    /**
     * The buyer received {@code receivedQuantity} of a shipped order: record the receipt, mark the order
     * RECEIVED and create the supplier's receivable, all in one transaction. The receivable's amount is
     * what was received, not what was ordered.
     */
    public CommandExecutor.Result receive(String requestId, long id, int receivedQuantity) {
        return commands.execute(requestId, RECEIVE, id, CommandLog.fingerprint(RECEIVE, id, receivedQuantity), () -> {
            PurchaseOrder order = find(id);
            if (receivedQuantity < 1 || receivedQuantity > order.getQuantity()) {
                throw new BusinessException(ScfErrorCode.INVALID_QUANTITY);
            }
            move(order, OrderStatus.RECEIVED);

            Instant now = clock.instant();
            var receipt = new GoodsReceipt();
            receipt.setId(IdWorker.getId());
            receipt.setOrderId(order.getId());
            receipt.setReceivedQuantity(receivedQuantity);
            receipt.setAmount(order.getUnitPrice().multiply(BigDecimal.valueOf(receivedQuantity)));
            receipt.setReceivedAt(now);
            receipt.setCreatedAt(now);
            receipts.insert(receipt);

            var receivable = new Receivable();
            receivable.setId(IdWorker.getId());
            receivable.setOrderId(order.getId());
            receivable.setReceiptId(receipt.getId());
            receivable.setCreditorId(order.getSupplierId());
            receivable.setDebtorId(order.getBuyerId());
            receivable.setAmount(receipt.getAmount());
            receivable.setCurrency(order.getCurrency());
            receivable.setDueDate(LocalDate.ofInstant(now, ZoneOffset.UTC).plusDays(order.getPaymentTermDays()));
            receivables.create(receivable);
            events.goodsReceived(order, receipt, receivable, now);
        });
    }

    public CommandExecutor.Result cancel(String requestId, long id) {
        return commands.execute(requestId, CANCEL, id, CommandLog.fingerprint(CANCEL, id), () -> {
            PurchaseOrder order = find(id);
            move(order, OrderStatus.CANCELLED);
            events.orderCancelled(order, order.getUpdatedAt());
        });
    }

    public PurchaseOrder find(long id) {
        PurchaseOrder order = orders.selectById(id);
        if (order == null) {
            throw new BusinessException(ScfErrorCode.ORDER_NOT_FOUND);
        }
        return order;
    }

    public Optional<GoodsReceipt> findReceipt(long orderId) {
        return Optional.ofNullable(receipts.selectOne(
                new LambdaQueryWrapper<GoodsReceipt>().eq(GoodsReceipt::getOrderId, orderId)));
    }

    private void move(PurchaseOrder order, OrderStatus to) {
        if (!order.getStatus().canTransitionTo(to)) {
            throw new BusinessException(ScfErrorCode.ILLEGAL_TRANSITION,
                    "Order " + order.getOrderNo() + " is " + order.getStatus() + " and cannot become " + to);
        }
        order.setStatus(to);
        order.setUpdatedAt(clock.instant());
        if (orders.updateById(order) != 1) {
            throw new BusinessException(ScfErrorCode.CONCURRENT_UPDATE);
        }
    }
}
