package io.github.yitingzhiqi.trustscf.scf.events;

import io.github.yitingzhiqi.trustscf.reconcile.api.DocumentType;
import io.github.yitingzhiqi.trustscf.reconcile.api.ReconDocument;
import io.github.yitingzhiqi.trustscf.reconcile.api.SourceParty;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Optional;

/**
 * Which reconciliation document an order event stands for (T111, ADR-0013 addendum). scf-core anchors the
 * document's hash when it commits the event; reconcile stores the same document when it consumes the event.
 * Both call this one method, so the two hashes are equal by construction.
 *
 * <ul>
 *   <li>{@code ORDER_PLACED} → ORDER: the buyer's order, quantity and amount as ordered</li>
 *   <li>{@code GOODS_RECEIVED} → RECEIPT {@code GR-<id>}: the quantity the buyer accepted. The source party
 *       is the buyer, because the buyer records the receipt in scf-core</li>
 *   <li>anything else, or an order without a batch number → no document</li>
 * </ul>
 * Invoices and payments are not scf-core's documents: the seller and the financier keep pushing them.
 * {@code issuedOn} is the UTC date of {@code occurredAt}.
 */
public final class OrderEventDocuments {

    private OrderEventDocuments() {
    }

    public static Optional<ReconDocument> toDocument(OrderEvent event) {
        if (event.batchNo() == null) {
            return Optional.empty();
        }
        LocalDate day = LocalDate.ofInstant(event.occurredAt(), ZoneOffset.UTC);
        return switch (event.type()) {
            case ORDER_PLACED -> Optional.of(new ReconDocument(event.batchNo(), DocumentType.ORDER, event.orderNo(),
                    SourceParty.BUYER, event.orderNo(), null, event.quantity(), event.orderAmount(), event.currency(),
                    day));
            case GOODS_RECEIVED -> Optional.of(new ReconDocument(event.batchNo(), DocumentType.RECEIPT,
                    event.receipt().receiptNo(), SourceParty.BUYER, event.orderNo(), null,
                    event.receipt().receivedQuantity(), null, null, day));
            case ORDER_SHIPPED, ORDER_CANCELLED -> Optional.empty();
        };
    }
}
