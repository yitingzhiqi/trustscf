package io.github.yitingzhiqi.trustscf.riskagent.tool;

import static io.github.yitingzhiqi.trustscf.riskagent.tool.ToolCalls.call;
import static io.github.yitingzhiqi.trustscf.riskagent.tool.ToolCalls.numericId;

import io.github.yitingzhiqi.trustscf.riskagent.scf.ScfCoreApi;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

/**
 * Read-only tools over scf-core: the order (and its shipment batch), the goods receipt with the receivable it
 * created, the receivable, and one financing. scf-core authorises them by the {@code RISK_AGENT} role (T112).
 *
 * <p>Failures become {@link io.github.yitingzhiqi.trustscf.common.ai.AgentToolException} with a short text the
 * model may read and act on ("not found", "try later"); scf-core's addresses and response bodies never reach it.
 */
@Component
public class ScfCoreTools implements RiskTool {

    private static final String SERVICE = "scf-core";

    private final ScfCoreApi scf;

    public ScfCoreTools(ScfCoreApi scf) {
        this.scf = scf;
    }

    @Tool(name = "getReceivable", description = "按应收账款 id 查询一笔应收：编号、对应订单、债权人（供应商）、"
            + "债务人（买方）、金额、币种、到期日和状态（CREATED 待确权、CONFIRMED 已确权、FINANCING_REQUESTED 已申请融资、"
            + "FINANCED 已融资、SETTLED 已结清、CANCELLED 已取消）。")
    @ToolAccess(AccessLevel.READ_ONLY)
    public ScfCoreApi.ReceivableView getReceivable(
            @ToolParam(description = "应收账款 id，十进制数字字符串，例如 \"712345678901234567\"") String receivableId) {
        String id = numericId("receivableId", receivableId);
        return call(SERVICE, "receivable " + id, () -> scf.receivable(id));
    }

    @Tool(name = "getOrder", description = "按订单 id 查询采购订单：编号、发货批次号 batchNo（用来查该批货物的温度、"
            + "存证和对账）、买方、供应商、货品、数量、单价、账期天数、状态和发货时间。")
    @ToolAccess(AccessLevel.READ_ONLY)
    public ScfCoreApi.OrderView getOrder(
            @ToolParam(description = "订单 id，十进制数字字符串，例如应收里的 orderId") String orderId) {
        String id = numericId("orderId", orderId);
        return call(SERVICE, "order " + id, () -> scf.order(id));
    }

    @Tool(name = "getGoodsReceipt", description = "按订单 id 查询收货单：实收数量、收货金额、收货时间，以及收货时"
            + "生成的那笔应收。订单还没收货时返回未找到。")
    @ToolAccess(AccessLevel.READ_ONLY)
    public ScfCoreApi.ReceiptView getGoodsReceipt(
            @ToolParam(description = "订单 id，十进制数字字符串") String orderId) {
        String id = numericId("orderId", orderId);
        return call(SERVICE, "goods receipt of order " + id, () -> scf.receipt(id));
    }

    @Tool(name = "getFinancing", description = "查询一笔应收下的一笔融资申请：编号、申请金额、状态（REQUESTED 待审批、"
            + "APPROVED 已批准、PENDING_CONFIRMATION 待人工确认放款、DISBURSED 已放款、SETTLED 已结清、REJECTED 已拒绝）"
            + "和时间。"
            + "需要应收 id 和融资 id 两个参数。")
    @ToolAccess(AccessLevel.READ_ONLY)
    public ScfCoreApi.FinancingView getFinancing(
            @ToolParam(description = "应收账款 id，十进制数字字符串") String receivableId,
            @ToolParam(description = "融资 id，十进制数字字符串") String financingId) {
        String receivable = numericId("receivableId", receivableId);
        String financing = numericId("financingId", financingId);
        return call(SERVICE, "financing " + financing + " of receivable " + receivable,
                () -> scf.financing(receivable, financing));
    }
}
