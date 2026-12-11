package io.github.yitingzhiqi.trustscf.riskagent.downstream;

import java.time.Instant;
import java.util.List;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.service.annotation.GetExchange;

/** reconcile's read endpoints (T106/T107); the subset of their views the agent needs. */
public interface ReconcileApi {

    record DocumentRef(String docType, String docNo, String sourceParty) {
    }

    record DiscrepancyView(long id, String type, String orderNo, String invoiceNo, Integer quantityDiff,
            String amountDiff, String currency, List<DocumentRef> documents) {
    }

    record RunView(long runId, String batchNo, int documentCount, int discrepancyCount, Instant createdAt,
            List<DiscrepancyView> discrepancies) {
    }

    /** @param status {@code MATCH}, {@code MISMATCH} or {@code NOT_ANCHORED} */
    record CheckedView(DocumentRef document, String status) {
    }

    /** @param verdict {@code TAMPERED}, {@code AUTHENTIC} or {@code UNDECIDABLE} */
    record ArbitrationView(String verdict, List<CheckedView> documents) {
    }

    @GetExchange("/api/reconcile/batches/{batchNo}/runs/latest")
    RunView latestRun(@PathVariable String batchNo);

    @GetExchange("/api/reconcile/discrepancies/{discrepancyId}/arbitration")
    ArbitrationView arbitrate(@PathVariable String discrepancyId);
}
