package io.github.yitingzhiqi.trustscf.mcp;

import io.modelcontextprotocol.common.McpTransportContext;
import java.math.BigDecimal;
import org.springframework.ai.mcp.annotation.McpTool;
import org.springframework.ai.mcp.annotation.McpTool.McpAnnotations;
import org.springframework.ai.mcp.annotation.McpToolParam;
import org.springframework.core.ParameterizedTypeReference;

/** Orders, receivables and financings from scf-core, which decides per document whether the caller may see it. */
class TradeTools {

    /** Ids are strings: they are 64-bit numbers, which JSON clients would round. */
    record Order(String id, String orderNo, String batchNo, String buyerId, String supplierId, String sku,
            int quantity, BigDecimal unitPrice, String currency, int paymentTermDays, String status, String shippedAt,
            String createdAt) {
    }

    record Receivable(String id, String receivableNo, String orderId, String creditorId, String debtorId,
            BigDecimal amount, String currency, String dueDate, String status) {
    }

    record Receipt(String id, String orderId, int receivedQuantity, BigDecimal amount, String receivedAt,
            Receivable receivable) {
    }

    record Financing(String id, String financingNo, String receivableId, String applicationRef, BigDecimal amount,
            String status, String createdAt, String updatedAt) {
    }

    private final Downstream scf;

    TradeTools(Downstream scf) {
        this.scf = scf;
    }

    @McpTool(name = "get_order", generateOutputSchema = true, description = "按订单 id 查询订单：买卖双方、货品、数量、单价、状态，以及发货批次号 "
            + "batchNo（查温度和对账要用）。", annotations = @McpAnnotations(title = "查询订单", readOnlyHint = true,
                    destructiveHint = false, idempotentHint = true, openWorldHint = false))
    public Order getOrder(McpTransportContext context,
            @McpToolParam(description = "订单 id，十进制数字字符串") String orderId) {
        String id = Arguments.numericId("orderId", orderId);
        return scf.get(Caller.from(context), "订单 " + id, new ParameterizedTypeReference<>() { },
                "/api/scf/orders/{id}", id);
    }

    @McpTool(name = "get_goods_receipt", generateOutputSchema = true, description = "按订单 id 查询收货单，以及收货后产生的应收账款（含应收 id 与状态）。",
            annotations = @McpAnnotations(title = "查询收货单", readOnlyHint = true, destructiveHint = false,
                    idempotentHint = true, openWorldHint = false))
    public Receipt getGoodsReceipt(McpTransportContext context,
            @McpToolParam(description = "订单 id，十进制数字字符串") String orderId) {
        String id = Arguments.numericId("orderId", orderId);
        return scf.get(Caller.from(context), "订单 " + id + " 的收货单", new ParameterizedTypeReference<>() { },
                "/api/scf/orders/{id}/receipt", id);
    }

    @McpTool(name = "get_receivable", generateOutputSchema = true, description = "按应收 id 查询应收账款：债权人、债务人、金额、到期日、状态。",
            annotations = @McpAnnotations(title = "查询应收账款", readOnlyHint = true, destructiveHint = false,
                    idempotentHint = true, openWorldHint = false))
    public Receivable getReceivable(McpTransportContext context,
            @McpToolParam(description = "应收 id，十进制数字字符串") String receivableId) {
        String id = Arguments.numericId("receivableId", receivableId);
        return scf.get(Caller.from(context), "应收 " + id, new ParameterizedTypeReference<>() { },
                "/api/scf/receivables/{id}", id);
    }

    @McpTool(name = "get_financing", generateOutputSchema = true, description = "按应收 id 和融资 id 查询融资申请：金额与状态。",
            annotations = @McpAnnotations(title = "查询融资", readOnlyHint = true, destructiveHint = false,
                    idempotentHint = true, openWorldHint = false))
    public Financing getFinancing(McpTransportContext context,
            @McpToolParam(description = "应收 id，十进制数字字符串") String receivableId,
            @McpToolParam(description = "融资 id，十进制数字字符串") String financingId) {
        String receivable = Arguments.numericId("receivableId", receivableId);
        String id = Arguments.numericId("financingId", financingId);
        return scf.get(Caller.from(context), "融资 " + id, new ParameterizedTypeReference<>() { },
                "/api/scf/receivables/{receivable}/financings/{id}", receivable, id);
    }
}
