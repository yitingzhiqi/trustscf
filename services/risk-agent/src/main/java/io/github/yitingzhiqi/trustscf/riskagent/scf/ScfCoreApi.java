package io.github.yitingzhiqi.trustscf.riskagent.scf;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.service.annotation.GetExchange;

/**
 * Declarative client of scf-core's read endpoints (ADR-005: RestClient + {@code @HttpExchange}). The caller
 * headers are added once, by the client's defaults, in {@link ScfCoreConfiguration}.
 */
public interface ScfCoreApi {

    /** The subset of scf-core's {@code ReceivableView} the agent needs; ids travel as strings (64-bit). */
    record ReceivableView(String id, String receivableNo, String orderId, String creditorId, String debtorId,
            BigDecimal amount, String currency, LocalDate dueDate, String status) {
    }

    /** The subset of scf-core's {@code OrderView}; {@code batchNo} links the order to IoT and reconciliation. */
    record OrderView(String id, String orderNo, String batchNo, String buyerId, String supplierId, String sku,
            int quantity, BigDecimal unitPrice, String currency, int paymentTermDays, String status,
            Instant shippedAt, Instant createdAt) {
    }

    /** scf-core's {@code ReceiptView}: the goods receipt and the receivable it created. */
    record ReceiptView(String id, String orderId, int receivedQuantity, BigDecimal amount, Instant receivedAt,
            ReceivableView receivable) {
    }

    /** The subset of scf-core's {@code FinancingView}. */
    record FinancingView(String id, String financingNo, String receivableId, String applicationRef, BigDecimal amount,
            String status, Instant createdAt, Instant updatedAt) {
    }

    @GetExchange("/api/scf/receivables/{id}")
    ReceivableView receivable(@PathVariable String id);

    @GetExchange("/api/scf/orders/{id}")
    OrderView order(@PathVariable String id);

    @GetExchange("/api/scf/orders/{id}/receipt")
    ReceiptView receipt(@PathVariable String id);

    @GetExchange("/api/scf/receivables/{receivableId}/financings/{id}")
    FinancingView financing(@PathVariable String receivableId, @PathVariable String id);
}
