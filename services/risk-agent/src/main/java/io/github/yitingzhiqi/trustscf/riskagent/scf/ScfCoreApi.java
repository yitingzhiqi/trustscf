package io.github.yitingzhiqi.trustscf.riskagent.scf;

import java.math.BigDecimal;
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

    @GetExchange("/api/scf/receivables/{id}")
    ReceivableView receivable(@PathVariable String id);
}
