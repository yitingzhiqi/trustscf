package io.github.yitingzhiqi.trustscf.riskagent.tool;

import static io.github.yitingzhiqi.trustscf.riskagent.tool.ToolCalls.call;
import static io.github.yitingzhiqi.trustscf.riskagent.tool.ToolCalls.numericId;

import io.github.yitingzhiqi.trustscf.common.ai.AgentToolException;
import io.github.yitingzhiqi.trustscf.riskagent.downstream.ReconcileApi;
import io.github.yitingzhiqi.trustscf.riskagent.scf.ScfCoreApi;
import io.github.yitingzhiqi.trustscf.scf.events.BatchNumbers;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

/** Read-only tools over reconcile: the latest four-way reconciliation of a batch, and chain arbitration. */
@Component
public class ReconcileTools implements RiskTool {

    private static final Logger log = LoggerFactory.getLogger(ReconcileTools.class);
    // Receivable due dates follow the business calendar in China.
    private static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Shanghai");
    private static final String SERVICE = "reconcile";
    static final int MAX_LISTED = 20;

    private final ReconcileApi reconcile;
    private final ScfCoreApi scf;
    private final Clock clock;

    public ReconcileTools(ReconcileApi reconcile, ScfCoreApi scf, Clock clock) {
        this.reconcile = reconcile;
        this.scf = scf;
        this.clock = clock;
    }

    /** @param discrepancies the first {@value #MAX_LISTED}; {@code discrepancyCount} is the full number */
    public record Reconciliation(long runId, String batchNo, int documentCount, int discrepancyCount,
            String createdAt, List<ToolDiscrepancy> discrepancies, String asOfDate,
            String receivableDueDate, Integer notYetDueCount) {
    }

    public record ToolDiscrepancy(long id, String type, String orderNo, String invoiceNo, Integer quantityDiff,
            String amountDiff, String currency, List<ReconcileApi.DocumentRef> documents, String paymentDue) {
    }

    private record ReceivableDue(String orderNo, LocalDate dueDate) {
        String paymentDue(ReconcileApi.DiscrepancyView item, LocalDate asOfDate) {
            if (!"MISSING_PAYMENT".equals(item.type())) {
                return null;
            }
            if (orderNo == null) {
                return "UNKNOWN";
            }
            if (!orderNo.equals(item.orderNo())) {
                return null;
            }
            if (dueDate == null) {
                return "UNKNOWN";
            }
            return asOfDate.isAfter(dueDate) ? "OVERDUE" : "NOT_YET_DUE";
        }
    }

    @Tool(name = "getLatestReconciliation", description = "按发货批次号查询最近一次四方对账（订单、收货单、发票、付款"
            + "凭据）的结果：凭据数、差异数，以及前 20 条差异（类型、订单号、发票号、数量差、金额差、涉及的凭据）。"
            + "差异 id 可用于 arbitrateDiscrepancy。paymentDue=NOT_YET_DUE 表示应收未到期、尚未付款属正常。")
    @ToolAccess(AccessLevel.READ_ONLY)
    public Reconciliation getLatestReconciliation(
            @ToolParam(description = "发货批次号，同订单的 batchNo") String batchNo,
            @ToolParam(required = false, description = "本次评估的应收账款 id，传入后会标注缺付款差异是否已到期")
            String receivableId) {
        String batch = batchNo == null ? "" : batchNo.trim();
        if (!BatchNumbers.isValid(batch)) {
            throw new AgentToolException("batchNo must match " + BatchNumbers.PATTERN);
        }
        String id = receivableId == null ? null : numericId("receivableId", receivableId);
        ReconcileApi.RunView run = call(SERVICE, "reconciliation of batch " + batch, () -> reconcile.latestRun(batch));
        List<ReconcileApi.DiscrepancyView> all = run.discrepancies() == null ? List.of() : run.discrepancies();
        LocalDate asOfDate = id == null ? null : LocalDate.now(clock.withZone(BUSINESS_ZONE));
        ReceivableDue due = id == null ? null : receivableDue(id);
        List<ToolDiscrepancy> listed = new ArrayList<>();
        int notYetDue = 0;
        for (ReconcileApi.DiscrepancyView item : all) {
            String paymentDue = due == null ? null : due.paymentDue(item, asOfDate);
            if ("NOT_YET_DUE".equals(paymentDue)) {
                notYetDue++;
            }
            if (listed.size() < MAX_LISTED) {
                listed.add(new ToolDiscrepancy(item.id(), item.type(), item.orderNo(), item.invoiceNo(),
                        item.quantityDiff(), item.amountDiff(), item.currency(), item.documents(), paymentDue));
            }
        }
        return new Reconciliation(run.runId(), run.batchNo(), run.documentCount(), run.discrepancyCount(),
                run.createdAt() == null ? null : run.createdAt().toString(), List.copyOf(listed),
                asOfDate == null ? null : asOfDate.toString(),
                due == null || due.dueDate() == null ? null : due.dueDate().toString(),
                due == null ? null : notYetDue);
    }

    private ReceivableDue receivableDue(String id) {
        try {
            ScfCoreApi.ReceivableView receivable = call("scf-core", "receivable " + id, () -> scf.receivable(id));
            String orderId = numericId("orderId", receivable.orderId());
            ScfCoreApi.OrderView order = call("scf-core", "order " + orderId, () -> scf.order(orderId));
            if (order.orderNo() == null || order.orderNo().isBlank()) {
                throw new AgentToolException("scf-core order number is missing");
            }
            return new ReceivableDue(order.orderNo(), receivable.dueDate());
        } catch (AgentToolException e) {
            log.warn("Unable to load receivable and order details for reconciliation payment due status");
            return new ReceivableDue(null, null);
        }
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
