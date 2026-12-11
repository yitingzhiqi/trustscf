package io.github.yitingzhiqi.trustscf.scf.event;

import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import io.github.yitingzhiqi.trustscf.reconcile.api.DocumentHashing;
import io.github.yitingzhiqi.trustscf.reconcile.api.ReconDocument;
import io.github.yitingzhiqi.trustscf.scf.ScfProperties;
import io.github.yitingzhiqi.trustscf.scf.events.OrderEvent;
import io.github.yitingzhiqi.trustscf.scf.events.OrderEventDocuments;
import io.github.yitingzhiqi.trustscf.scf.events.ReceivableStateChangedEvent;
import io.github.yitingzhiqi.trustscf.scf.events.ScfTopics;
import io.github.yitingzhiqi.trustscf.scf.order.GoodsReceipt;
import io.github.yitingzhiqi.trustscf.scf.order.PurchaseOrder;
import io.github.yitingzhiqi.trustscf.scf.order.PurchaseOrderMapper;
import io.github.yitingzhiqi.trustscf.scf.outbox.LedgerOutboxRepository;
import io.github.yitingzhiqi.trustscf.scf.receivable.Receivable;
import io.github.yitingzhiqi.trustscf.scf.receivable.ReceivableStatus;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.Optional;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/**
 * Records business events (T111). Every method must run inside the command transaction of the change it
 * describes: the event row, and for an order with a batch number the anchor of its reconciliation
 * document, commit or roll back together with the change itself. Nothing here talks to Kafka or the
 * ledger; the outbox dispatchers do that afterwards.
 *
 * <p>scf-core is the source party of the ORDER and RECEIPT documents, so it anchors them (ADR-0013: a
 * source party anchors its original before anyone can change it). The hash is taken from the same
 * {@link OrderEventDocuments} mapping reconcile applies to the event, so the two always agree.
 */
@Component
public class BusinessEvents {

    private final EventOutboxRepository events;
    private final LedgerOutboxRepository ledger;
    private final PurchaseOrderMapper orders;
    private final JsonMapper json;
    private final String orderTopic;
    private final String receivableTopic;

    BusinessEvents(EventOutboxRepository events, LedgerOutboxRepository ledger, PurchaseOrderMapper orders,
            JsonMapper json, ScfProperties properties) {
        this.events = events;
        this.ledger = ledger;
        this.orders = orders;
        this.json = json;
        this.orderTopic = ScfTopics.forEnv(properties.events().env(), ScfTopics.ORDER_EVENTS);
        this.receivableTopic = ScfTopics.forEnv(properties.events().env(), ScfTopics.RECEIVABLE_STATE_CHANGED);
    }

    public void orderPlaced(PurchaseOrder order, Instant now) {
        order(OrderEvent.Type.ORDER_PLACED, order, null, null, now);
    }

    public void orderShipped(PurchaseOrder order, Instant now) {
        order(OrderEvent.Type.ORDER_SHIPPED, order, null, null, now);
    }

    public void goodsReceived(PurchaseOrder order, GoodsReceipt receipt, Receivable receivable, Instant now) {
        order(OrderEvent.Type.GOODS_RECEIVED, order, receipt, receivable, now);
    }

    public void orderCancelled(PurchaseOrder order, Instant now) {
        order(OrderEvent.Type.ORDER_CANCELLED, order, null, null, now);
    }

    /** {@code from} is null for a receivable that was just created. */
    public void receivableChanged(Receivable receivable, ReceivableStatus from, Instant now) {
        PurchaseOrder order = orders.selectById(receivable.getOrderId());
        var event = new ReceivableStateChangedEvent(ReceivableStateChangedEvent.SCHEMA_VERSION, newEventId(), now,
                String.valueOf(receivable.getId()), receivable.getReceivableNo(),
                order == null ? null : order.getOrderNo(), order == null ? null : order.getBatchNo(),
                receivable.getCreditorId(), receivable.getDebtorId(), receivable.getAmount(), receivable.getCurrency(),
                receivable.getDueDate(), from == null ? null : from.name(), receivable.getStatus().name());
        events.insert(event.eventId(), receivableTopic, event.receivableNo(), json.writeValueAsString(event), now);
    }

    private void order(OrderEvent.Type type, PurchaseOrder o, GoodsReceipt receipt, Receivable receivable,
            Instant now) {
        OrderEvent.Receipt r = receipt == null ? null
                : new OrderEvent.Receipt(String.valueOf(receipt.getId()), receiptNo(receipt),
                        receipt.getReceivedQuantity(), receipt.getAmount(), String.valueOf(receivable.getId()),
                        receivable.getReceivableNo());
        var event = new OrderEvent(OrderEvent.SCHEMA_VERSION, newEventId(), type, now, String.valueOf(o.getId()),
                o.getOrderNo(), o.getBatchNo(), o.getBuyerId(), o.getSupplierId(), o.getSku(), o.getQuantity(),
                o.getUnitPrice(), o.getUnitPrice().multiply(BigDecimal.valueOf(o.getQuantity())), o.getCurrency(),
                o.getStatus().name(), r);
        events.insert(event.eventId(), orderTopic, event.orderNo(), json.writeValueAsString(event), now);
        Optional<ReconDocument> document = OrderEventDocuments.toDocument(event);
        document.ifPresent(d -> ledger.insertAnchor(d.businessKey(), DocumentHashing.canonicalJson(d), now));
    }

    /** Receipt number as documents and the demo show it. */
    public static String receiptNo(GoodsReceipt receipt) {
        return "GR-" + receipt.getId();
    }

    private static String newEventId() {
        return "EVT-" + IdWorker.getIdStr();
    }
}
