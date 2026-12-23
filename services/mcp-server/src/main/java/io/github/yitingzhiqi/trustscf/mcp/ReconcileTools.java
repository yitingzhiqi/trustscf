package io.github.yitingzhiqi.trustscf.mcp;

import io.modelcontextprotocol.common.McpTransportContext;
import java.util.List;
import org.springframework.ai.mcp.annotation.McpTool;
import org.springframework.ai.mcp.annotation.McpTool.McpAnnotations;
import org.springframework.ai.mcp.annotation.McpToolParam;
import org.springframework.core.ParameterizedTypeReference;

/** Four-party reconciliation results. */
class ReconcileTools {

    static final int MAX_LISTED = 20;

    record DocumentRef(String docType, String docNo, String sourceParty) {
    }

    record Discrepancy(String id, String type, String orderNo, String invoiceNo, Integer quantityDiff,
            String amountDiff, String currency, List<DocumentRef> documents) {
    }

    /** @param discrepancies at most {@value #MAX_LISTED}; discrepancyCount is the full number */
    record Run(String runId, String batchNo, int documentCount, int discrepancyCount, String createdAt,
            List<Discrepancy> discrepancies) {
    }

    record CheckedDocument(DocumentRef document, String status) {
    }

    record Arbitration(String verdict, List<CheckedDocument> documents) {
    }

    private final Downstream reconcile;

    ReconcileTools(Downstream reconcile) {
        this.reconcile = reconcile;
    }

    @McpTool(name = "get_latest_reconciliation", generateOutputSchema = true, description = "按批次号查询最近一次四方对账：单据数、差异数和差异明细"
            + "（最多列 20 条）。", annotations = @McpAnnotations(title = "查询对账结果", readOnlyHint = true,
                    destructiveHint = false, idempotentHint = true, openWorldHint = false))
    public Run getLatestReconciliation(McpTransportContext context,
            @McpToolParam(description = "批次号，例如 BATCH-00002") String batchNo) {
        String batch = Arguments.batchNo(batchNo);
        Run run = reconcile.get(Caller.from(context), "批次 " + batch + " 的对账结果",
                new ParameterizedTypeReference<>() { }, "/api/reconcile/batches/{batch}/runs/latest", batch);
        return new Run(run.runId(), run.batchNo(), run.documentCount(), run.discrepancyCount(), run.createdAt(),
                run.discrepancies().stream().limit(MAX_LISTED).toList());
    }

    @McpTool(name = "arbitrate_discrepancy", generateOutputSchema = true, description = "把一条对账差异涉及的单据与区块链存证比对，看哪一方的单据被改过。"
            + "verdict：TAMPERED 有单据与链上不符，AUTHENTIC 全部一致，UNDECIDABLE 无法判断。",
            annotations = @McpAnnotations(title = "差异链上仲裁", readOnlyHint = true, destructiveHint = false,
                    idempotentHint = true, openWorldHint = false))
    public Arbitration arbitrateDiscrepancy(McpTransportContext context,
            @McpToolParam(description = "差异 id，来自 get_latest_reconciliation") String discrepancyId) {
        String id = Arguments.numericId("discrepancyId", discrepancyId);
        return reconcile.get(Caller.from(context), "差异 " + id, new ParameterizedTypeReference<>() { },
                "/api/reconcile/discrepancies/{id}/arbitration", id);
    }
}
