package io.github.yitingzhiqi.trustscf.scf.access;

import io.github.yitingzhiqi.trustscf.common.core.error.BusinessException;
import io.github.yitingzhiqi.trustscf.common.core.error.CommonErrorCode;
import io.github.yitingzhiqi.trustscf.scf.order.OrderService;
import io.github.yitingzhiqi.trustscf.scf.order.PurchaseOrder;
import io.github.yitingzhiqi.trustscf.scf.receivable.Receivable;
import io.github.yitingzhiqi.trustscf.scf.receivable.ReceivableService;
import org.springframework.stereotype.Component;

/**
 * Who may do what in scf-core (T112, risk R4). Controllers call it <em>before</em> the command
 * runs, so a forbidden request never reaches the idempotency log: replaying someone else's
 * request id does not return their stored result.
 *
 * <p>Parties (buyer, supplier) must hold the role <em>and</em> be the party named on the record;
 * {@link Role#FUNDER} and {@link Role#RISK_AGENT} act on any record. The party ids on orders and
 * receivables never change, so checking them outside the command transaction is safe.
 *
 * <p>A record that does not exist is 404 before any check; a record the caller may not touch is
 * 403 ({@link CommonErrorCode#FORBIDDEN}).
 */
@Component
public class AccessPolicy {

    private final OrderService orders;
    private final ReceivableService receivables;

    public AccessPolicy(OrderService orders, ReceivableService receivables) {
        this.orders = orders;
        this.receivables = receivables;
    }

    /** Only a buyer places an order, and only in its own name. */
    public void placeOrder(Caller caller, String buyerId) {
        require(caller.is(Role.BUYER, buyerId));
    }

    public void readOrder(Caller caller, long orderId) {
        PurchaseOrder order = orders.find(orderId);
        require(isParty(caller, order) || canReadAll(caller));
    }

    public void shipOrder(Caller caller, long orderId) {
        require(caller.is(Role.SUPPLIER, orders.find(orderId).getSupplierId()));
    }

    public void receiveOrder(Caller caller, long orderId) {
        require(caller.is(Role.BUYER, orders.find(orderId).getBuyerId()));
    }

    /** Either party may call the deal off; the state machine decides whether it still can be. */
    public void cancelOrder(Caller caller, long orderId) {
        require(isParty(caller, orders.find(orderId)));
    }

    public void readReceivable(Caller caller, long receivableId) {
        Receivable receivable = receivables.find(receivableId);
        require(isParty(caller, receivable) || canReadAll(caller));
    }

    /** 确权: only the debtor (the buyer) acknowledges the debt. This is the R4 fix. */
    public void confirmReceivable(Caller caller, long receivableId) {
        require(caller.is(Role.BUYER, receivables.find(receivableId).getDebtorId()));
    }

    /** The creditor withdraws its own receivable. */
    public void cancelReceivable(Caller caller, long receivableId) {
        require(caller.is(Role.SUPPLIER, receivables.find(receivableId).getCreditorId()));
    }

    /** Only the creditor finances its receivable. */
    public void applyForFinancing(Caller caller, long receivableId) {
        require(caller.is(Role.SUPPLIER, receivables.find(receivableId).getCreditorId()));
    }

    /** Approve, reject, prepare disbursement, settle. The disbursement itself still needs the operator token. */
    public void decideFinancing(Caller caller, long receivableId) {
        receivables.find(receivableId);
        require(caller.has(Role.FUNDER));
    }

    /** List, replay and discard failed outbox messages (T615). */
    public void operateOutbox(Caller caller) {
        require(caller.has(Role.OPERATOR));
    }

    private static boolean isParty(Caller caller, PurchaseOrder order) {
        return caller.is(Role.BUYER, order.getBuyerId()) || caller.is(Role.SUPPLIER, order.getSupplierId());
    }

    private static boolean isParty(Caller caller, Receivable receivable) {
        return caller.is(Role.BUYER, receivable.getDebtorId()) || caller.is(Role.SUPPLIER, receivable.getCreditorId());
    }

    private static boolean canReadAll(Caller caller) {
        return caller.has(Role.FUNDER) || caller.has(Role.RISK_AGENT);
    }

    private static void require(boolean allowed) {
        if (!allowed) {
            throw new BusinessException(CommonErrorCode.FORBIDDEN);
        }
    }
}
