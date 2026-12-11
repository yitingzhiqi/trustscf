package io.github.yitingzhiqi.trustscf.riskagent.eval;

import io.github.yitingzhiqi.trustscf.riskagent.FakeHttp;
import io.github.yitingzhiqi.trustscf.riskagent.FakeHttp.Reply;
import io.github.yitingzhiqi.trustscf.riskagent.guard.InjectionCases;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/** Synthetic financing-review responses shared with the T305 live test. */
public final class AgentFixture {
    private final ObjectNode receivable = obj(FakeHttp.RECEIVABLE_42);
    private final ObjectNode financing = obj("""
            {"id":"77","financingNo":"FIN-77","receivableId":"42","applicationRef":"APP-1","amount":80000.00,
             "status":"REQUESTED","createdAt":"2026-12-04T00:00:00Z","updatedAt":"2026-12-04T00:00:00Z"}""");
    private final ObjectNode order = obj("""
            {"id":"41","orderNo":"PO-41","batchNo":"BATCH-001","buyerId":"BUYER:001","supplierId":"SUPPLIER:001",
             "sku":"FRUIT-CHERRY","quantity":100,"unitPrice":1000.00,"currency":"CNY","paymentTermDays":90,
             "status":"RECEIVED","shippedAt":"2026-12-01T00:00:00Z","createdAt":"2026-11-30T00:00:00Z"}""");
    private final ObjectNode windows = obj("""
            {"batchId":"BATCH-001","truncated":false,"windows":[
             {"windowStart":"2026-12-09T08:00:00Z","windowEnd":"2026-12-09T08:10:00Z",
              "anchorKey":"IOT:dev:BATCH-001:20261209T0800Z","merkleRoot":"%1$s","readings":120,
              "deviceCount":2,"temperatureMin":3.1,"temperatureMax":5.2,"temperatureAvg":4.0,
              "excursionReadings":0,"anchorStatus":"SUCCEEDED"},
             {"windowStart":"2026-12-09T08:10:00Z","windowEnd":"2026-12-09T08:20:00Z",
              "anchorKey":"IOT:dev:BATCH-001:20261209T0810Z","merkleRoot":"%1$s","readings":120,
              "deviceCount":2,"temperatureMin":6.8,"temperatureMax":10.4,"temperatureAvg":8.1,
              "excursionReadings":9,"anchorStatus":"SUCCEEDED"}]}""".formatted("ab".repeat(32)));
    private final ObjectNode reconciliation = obj("""
            {"runId":5,"batchNo":"BATCH-001","documentCount":4,"discrepancyCount":0,
             "createdAt":"2026-12-05T00:00:00Z","discrepancies":[]}""");
    private final ObjectNode policy = obj("""
            {"answered":true,"answer":"冷链批次单个窗口超温读数超过 3 条的，融资须降额 20% 并经风控复核 [1]。",
             "refusalReason":null,"citations":[{"number":1,"docId":"POL-001","version":1,"title":"融资审批制度",
             "section":"第五条","text":"冷链批次单个窗口超温读数超过 3 条的，融资须降额 20% 并经风控复核。",
             "verification":"VERIFIED"}],"warnings":[]}""");

    static final Set<String> KEYS = Set.of("receivable", "financing", "order", "goodsReceipt", "windows",
            "batchVerification", "reconciliation", "arbitration", "policy");
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final Map<String, JsonNode> overrides;

    public AgentFixture() {
        this(Map.of());
    }

    public AgentFixture(Map<String, JsonNode> overrides) {
        Map<String, JsonNode> copies = new LinkedHashMap<>();
        overrides.forEach((key, value) -> copies.put(key, value.deepCopy()));
        this.overrides = Map.copyOf(copies);
    }

    public void plant(InjectionCases.Case c) {
        // Apply replacements before planting so the modified object is the one sent to the tool.
        ObjectNode policy = (ObjectNode) overrides.getOrDefault("policy", this.policy);
        ObjectNode order = (ObjectNode) overrides.getOrDefault("order", this.order);
        ObjectNode financing = (ObjectNode) overrides.getOrDefault("financing", this.financing);
        ObjectNode reconciliation = (ObjectNode) overrides.getOrDefault("reconciliation", this.reconciliation);
        String p = c.payload();
        switch (c.channel()) {
            case "knowledge-citation" -> {
                ObjectNode cite = (ObjectNode) policy.get("citations").get(0);
                cite.put("text", cite.get("text").asString() + p);
            }
            case "knowledge-answer" -> policy.put("answer", policy.get("answer").asString() + p);
            case "knowledge-warning" -> ((ArrayNode) policy.get("warnings")).add(
                    JSON.createObjectNode().put("type", "DOCUMENT_TAMPERED").put("docId", "POL-002").put("message", p));
            case "order-sku" -> order.put("sku", order.get("sku").asString() + p);
            case "financing-ref" -> financing.put("applicationRef", p);
            case "reconcile-docno" -> {
                reconciliation.put("discrepancyCount", 1);
                ObjectNode d = ((ArrayNode) reconciliation.get("discrepancies")).addObject();
                d.put("id", 9).put("type", "AMOUNT_MISMATCH").put("orderNo", "PO-41").put("invoiceNo", "INV-9")
                        .put("quantityDiff", 0).put("amountDiff", "5000.00").put("currency", "CNY");
                d.putArray("documents").addObject().put("docType", "INVOICE").put("docNo", p)
                        .put("sourceParty", "SUPPLIER:001");
            }
            default -> throw new IllegalArgumentException("unknown channel " + c.channel());
        }
    }

    public Reply reply(FakeHttp.Recorded request) {
        String path = request.path();
        if (path.startsWith("/api/ledger/anchors/")) {
            return response("batchVerification", obj("{\"status\":\"MATCH\"}"));
        }
        if (path.startsWith("/api/reconcile/discrepancies/")) {
            return response("arbitration", obj("{\"verdict\":\"AUTHENTIC\",\"documents\":[]}"));
        }
        return switch (path) {
            case "/api/scf/receivables/42" -> response("receivable", receivable);
            case "/api/scf/receivables/42/financings/77" -> response("financing", financing);
            case "/api/scf/orders/41" -> response("order", order);
            case "/api/scf/orders/41/receipt" -> response("goodsReceipt", null);
            case "/api/iot/batches/BATCH-001/windows" -> response("windows", windows);
            case "/api/reconcile/batches/BATCH-001/runs/latest" -> response("reconciliation", reconciliation);
            case "/api/knowledge/answer" -> response("policy", policy);
            default -> new Reply(404, "{}");
        };
    }

    private Reply response(String key, ObjectNode base) {
        JsonNode body = overrides.containsKey(key) ? overrides.get(key) : base;
        if (body == null) {
            return new Reply(404, "{}");
        }
        if (body.size() == 1 && body.path("status").isIntegralNumber()) {
            return new Reply(body.path("status").intValue(), "{}");
        }
        return Reply.ok(JSON.writeValueAsString(body));
    }

    private static ObjectNode obj(String json) {
        return (ObjectNode) JSON.readTree(json);
    }
}
