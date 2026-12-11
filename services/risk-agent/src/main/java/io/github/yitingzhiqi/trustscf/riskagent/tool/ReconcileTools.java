package io.github.yitingzhiqi.trustscf.riskagent.tool;

import static io.github.yitingzhiqi.trustscf.riskagent.tool.ToolCalls.call;
import static io.github.yitingzhiqi.trustscf.riskagent.tool.ToolCalls.numericId;

import io.github.yitingzhiqi.trustscf.common.ai.AgentToolException;
import io.github.yitingzhiqi.trustscf.riskagent.downstream.ReconcileApi;
import io.github.yitingzhiqi.trustscf.scf.events.BatchNumbers;
import java.util.List;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

/** Read-only tools over reconcile: the latest four-way reconciliation of a batch, and chain arbitration. */
@Component
public class ReconcileTools implements RiskTool {

    private static final String SERVICE = "reconcile";
    static final int MAX_LISTED = 20;

    private final ReconcileApi reconcile;

    public ReconcileTools(ReconcileApi reconcile) {
        this.reconcile = reconcile;
    }

    /** @param discrepancies the first {@value #MAX_LISTED}; {@code discrepancyCount} is the full number */
    public record Reconciliation(long runId, String batchNo, int documentCount, int discrepancyCount,
            String createdAt, List<ReconcileApi.DiscrepancyView> discrepancies) {
    }

    @Tool(name = "getLatestReconciliation", description = "按发货批次号查询最近一次四方对账（订单、收货单、发票、付款"
            + "凭据）的结果：凭据数、差异数，以及前 20 条差异（类型、订单号、发票号、数量差、金额差、涉及的凭据）。"
            + "差异 id 可用于 arbitrateDiscrepancy。")
    @ToolAccess(AccessLevel.READ_ONLY)
    public Reconciliation getLatestReconciliation(
            @ToolParam(description = "发货批次号，同订单的 batchNo") String batchNo) {
        String batch = batchNo == null ? "" : batchNo.trim();
        if (!BatchNumbers.isValid(batch)) {
            throw new AgentToolException("batchNo must match " + BatchNumbers.PATTERN);
        }
        ReconcileApi.RunView run = call(SERVICE, "reconciliation of batch " + batch, () -> reconcile.latestRun(batch));
        List<ReconcileApi.DiscrepancyView> all = run.discrepancies() == null ? List.of() : run.discrepancies();
        return new Reconciliation(run.runId(), run.batchNo(), run.documentCount(), run.discrepancyCount(),
                run.createdAt() == null ? null : run.createdAt().toString(),
                List.copyOf(all.subList(0, Math.min(all.size(), MAX_LISTED))));
    }

    @Tool(name = "arbitrateDiscrepancy", description = "对一条对账差异做链上仲裁：把涉及的每份凭据与各自来源方的链上"
            + "存证比对。结论 TAMPERED 表示有凭据被改过，AUTHENTIC 表示凭据都未被改、差异是真实的业务差异，"
            + "UNDECIDABLE 表示有凭据未上链、无法判断。")
    @ToolAccess(AccessLevel.READ_ONLY)
    public ReconcileApi.ArbitrationView arbitrateDiscrepancy(
            @ToolParam(description = "差异 id，十进制数字字符串，来自 getLatestReconciliation") String discrepancyId) {
        String id = numericId("discrepancyId", discrepancyId);
        return call(SERVICE, "discrepancy " + id, () -> reconcile.arbitrate(id));
    }
}
