package io.github.yitingzhiqi.trustscf.scf.web;

import io.github.yitingzhiqi.trustscf.scf.access.AccessPolicy;
import io.github.yitingzhiqi.trustscf.scf.access.Caller;
import io.github.yitingzhiqi.trustscf.common.core.error.BusinessException;
import io.github.yitingzhiqi.trustscf.common.core.error.CommonErrorCode;
import io.github.yitingzhiqi.trustscf.scf.command.CommandExecutor;
import io.github.yitingzhiqi.trustscf.scf.events.BatchNumbers;
import io.github.yitingzhiqi.trustscf.scf.order.OrderService;
import io.github.yitingzhiqi.trustscf.scf.receivable.ReceivableService;
import io.github.yitingzhiqi.trustscf.scf.web.ScfViews.OrderView;
import io.github.yitingzhiqi.trustscf.scf.web.ScfViews.ReceiptView;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Orders and goods receipts. Every command needs an {@code Idempotency-Key} header (the request id):
 * a retry with the same key gets the same answer plus {@code Idempotent-Replayed: true}.
 */
@RestController
@RequestMapping("/api/scf/orders")
class OrderController {

    static final String REQUEST_ID = "Idempotency-Key";
    static final String REPLAYED = "Idempotent-Replayed";
    /** Generated party ids only, never names (same alphabet as ledger business keys). */
    static final String PARTY_ID = "[A-Za-z0-9][A-Za-z0-9:._-]*";

    record PlaceOrderBody(
            @NotBlank @Size(max = 64) @Pattern(regexp = PARTY_ID) String buyerId,
            @NotBlank @Size(max = 64) @Pattern(regexp = PARTY_ID) String supplierId,
            @NotBlank @Size(max = 64) @Pattern(regexp = PARTY_ID) String sku,
            @Min(1) @Max(1_000_000) int quantity,
            @NotNull @DecimalMin(value = "0.01") @Digits(integer = 12, fraction = 2) BigDecimal unitPrice,
            @Pattern(regexp = "[A-Z]{3}") String currency,
            @Min(0) @Max(365) Integer paymentTermDays,
            // T111: the shipment's IoT batch; orders with one are reconciled from scf-core's events.
            @Pattern(regexp = BatchNumbers.PATTERN) String batchNo) {
    }

    record ReceiveBody(@Min(1) int receivedQuantity) {
    }

    private final OrderService orders;
    private final ReceivableService receivables;
    private final AccessPolicy access;

    OrderController(OrderService orders, ReceivableService receivables, AccessPolicy access) {
        this.orders = orders;
        this.receivables = receivables;
        this.access = access;
    }

    @PostMapping
    ResponseEntity<OrderView> place(Caller caller, @RequestHeader(REQUEST_ID) String requestId,
            @Valid @RequestBody PlaceOrderBody body) {
        access.placeOrder(caller, body.buyerId());
        var result = orders.place(requestId, new OrderService.PlaceOrder(body.buyerId(), body.supplierId(), body.sku(),
                body.quantity(), body.unitPrice(), body.currency() == null ? "CNY" : body.currency(),
                body.paymentTermDays() == null ? 90 : body.paymentTermDays(), body.batchNo()));
        return respond(result, result.replayed() ? HttpStatus.OK : HttpStatus.CREATED, orderView(result));
    }

    @GetMapping("/{id}")
    OrderView get(Caller caller, @PathVariable long id) {
        access.readOrder(caller, id);
        return OrderView.of(orders.find(id));
    }

    @PostMapping("/{id}/shipment")
    ResponseEntity<OrderView> ship(Caller caller, @RequestHeader(REQUEST_ID) String requestId,
            @PathVariable long id) {
        access.shipOrder(caller, id);
        var result = orders.ship(requestId, id);
        return respond(result, HttpStatus.OK, orderView(result));
    }

    /** Goods received: creates the goods receipt and the supplier's receivable (state CREATED). */
    @PostMapping("/{id}/receipt")
    ResponseEntity<ReceiptView> receive(Caller caller, @RequestHeader(REQUEST_ID) String requestId,
            @PathVariable long id, @Valid @RequestBody ReceiveBody body) {
        access.receiveOrder(caller, id);
        var result = orders.receive(requestId, id, body.receivedQuantity());
        return respond(result, HttpStatus.OK, receiptView(result.id()));
    }

    @GetMapping("/{id}/receipt")
    ReceiptView receipt(Caller caller, @PathVariable long id) {
        access.readOrder(caller, id);
        return receiptView(id);
    }

    @PostMapping("/{id}/cancellation")
    ResponseEntity<OrderView> cancel(Caller caller, @RequestHeader(REQUEST_ID) String requestId,
            @PathVariable long id) {
        access.cancelOrder(caller, id);
        var result = orders.cancel(requestId, id);
        return respond(result, HttpStatus.OK, orderView(result));
    }

    private OrderView orderView(CommandExecutor.Result result) {
        return OrderView.of(orders.find(result.id()));
    }

    private ReceiptView receiptView(long orderId) {
        var receipt = orders.findReceipt(orderId)
                .orElseThrow(() -> new BusinessException(CommonErrorCode.NOT_FOUND, "This order has no goods receipt"));
        return ReceiptView.of(receipt, receivables.findByOrder(orderId).orElseThrow());
    }

    static <T> ResponseEntity<T> respond(CommandExecutor.Result result, HttpStatus status, T body) {
        var response = ResponseEntity.status(status);
        if (result.replayed()) {
            response.header(REPLAYED, "true");
        }
        return response.body(body);
    }
}
