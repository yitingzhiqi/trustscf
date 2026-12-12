package io.github.yitingzhiqi.trustscf.p1demo;

import io.github.yitingzhiqi.trustscf.demo.fisco.ChainMode;
import io.github.yitingzhiqi.trustscf.demo.fisco.FiscoReceipts;
import io.github.yitingzhiqi.trustscf.reconcile.api.DocumentHashing;
import io.github.yitingzhiqi.trustscf.reconcile.api.ReconDocument;
import java.io.PrintStream;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import tools.jackson.databind.JsonNode;

/**
 * P1 demo driver (T109): the business half of the cold-chain fruit story, after the IoT readings of the
 * shipment are anchored (run-p1-demo.sh does that part with the device simulator and the Flink job).
 *
 * <ol>
 *   <li>scf-core: order, shipment, receipt (creates the receivable), confirmation (确权), financing
 *       application, approval, disbursement with operator confirmation, settlement</li>
 *   <li>reconcile: the order and receipt arrive from scf-core's events (T111, anchored by scf-core); the
 *       seller's invoice and the payment are anchored and pushed by their parties; a clean run; then a
 *       tampered invoice, the discrepancy it causes and the arbitration against the chain</li>
 *   <li>ledger: every transaction of the story with its hash</li>
 * </ol>
 *
 * Every command carries an Idempotency-Key derived from {@code --run-id}, so running the driver again with
 * the same id replays the same run instead of creating a second order.
 */
public final class P1Demo {

    private static final Set<Integer> OK = Set.of(200);
    private static final Set<Integer> CREATED = Set.of(200, 201);
    private static final Set<Integer> ACCEPTED = Set.of(200, 202);
    private static final Set<Integer> FORBIDDEN = Set.of(403);
    // What gateway-edge would forward for each party's JWT (T112, ADR-0010).
    private static final Api.Caller BUYER = new Api.Caller("BUYER-0001", "BUYER");
    private static final Api.Caller SUPPLIER = new Api.Caller("SUPPLIER-0001", "SUPPLIER");
    private static final Api.Caller FUNDER = new Api.Caller("FUNDER-0001", "FUNDER");

    private final DemoConfig config;
    private final Api api;
    private final PrintStream out;
    private final ChainMode chainMode;

    P1Demo(DemoConfig config, Api api, PrintStream out) {
        this(config, api, out, ChainMode.MEMORY);
    }

    P1Demo(DemoConfig config, Api api, PrintStream out, ChainMode chainMode) {
        this.config = config;
        this.api = api;
        this.out = out;
        this.chainMode = chainMode;
    }

    public static void main(String[] args) {
        DemoConfig config;
        ChainMode chainMode;
        try {
            config = DemoConfig.parse(args, System.getenv());
            chainMode = ChainMode.parse(System.getenv("CHAIN"));
        } catch (IllegalArgumentException e) {
            boolean help = "help".equals(e.getMessage());
            if (!help) {
                System.err.println(e.getMessage());
            }
            System.err.print(DemoConfig.USAGE);
            System.exit(help ? 0 : 64);
            return;
        }
        try {
            new P1Demo(config, new Api(), System.out, chainMode).run();
        } catch (Api.DemoException e) {
            System.err.println("DEMO FAILED: " + e.getMessage());
            System.exit(1);
        }
    }

    void run() {
        out.println("Run id " + config.runId() + ", batch " + config.batchNo());
        StoryDocs.ScfOutcome scf = financeTheShipment();
        waitForLedger("RCV-" + scf.receivableId(), scf.financingNo(), List.of(
                "recon:" + config.batchNo() + ":ORDER:" + scf.orderNo(),
                "recon:" + config.batchNo() + ":RECEIPT:GR-" + scf.receiptId()));
        reconcile(scf);
        printLedger(scf.receivableId(), scf.financingNo());
    }

    // ------------------------------------------------------------------ scf-core
    StoryDocs.ScfOutcome financeTheShipment() {
        section("B. Receivable and financing (scf-core; every state change goes to the chain via the outbox)");
        Map<String, Object> order = new LinkedHashMap<>();
        order.put("buyerId", BUYER.id());
        order.put("supplierId", SUPPLIER.id());
        order.put("sku", "FRUIT-CHERRY-5KG");
        order.put("quantity", 1200);
        order.put("unitPrice", "86.50");
        order.put("currency", "CNY");
        order.put("paymentTermDays", 90);
        order.put("batchNo", config.batchNo()); // T111: the IoT batch of this shipment
        var placed = api.post(BUYER, scf("/api/scf/orders"), key("order"), order, null, CREATED).body();
        String orderId = placed.path("id").asString();
        String orderNo = placed.path("orderNo").asString();
        step("B1", "buyer places order", orderNo + " " + placed.path("quantity").asInt() + " boxes x "
                + money(placed.path("unitPrice")) + " " + placed.path("currency").asString() + ", batch "
                + placed.path("batchNo").asString() + ", " + placed.path("status").asString());

        var again = api.post(BUYER, scf("/api/scf/orders"), key("order"), order, null, CREATED);
        step("B1'", "same request sent again", "Idempotent-Replayed=" + again.replayed() + ", still "
                + again.body().path("orderNo").asString() + " (no second order)");

        var shipped = api.post(SUPPLIER, scf("/api/scf/orders/" + orderId + "/shipment"), key("ship"), null, null, OK).body();
        step("B2", "supplier ships the batch " + config.batchNo(), orderNo + " " + shipped.path("status").asString());

        var receipt = api.post(BUYER, scf("/api/scf/orders/" + orderId + "/receipt"), key("receive"),
                Map.of("receivedQuantity", placed.path("quantity").asInt()), null, OK).body();
        JsonNode receivable = receipt.path("receivable");
        String receivableId = receivable.path("id").asString();
        BigDecimal receivableAmount = new BigDecimal(receivable.path("amount").asString());
        step("B3", "buyer receives the goods", "receipt " + receipt.path("id").asString() + ", receivable "
                + receivable.path("receivableNo").asString() + " " + money(receivable.path("amount")) + " "
                + receivable.path("currency").asString() + " due " + receivable.path("dueDate").asString() + ", "
                + receivable.path("status").asString());

        var impersonated = api.post(SUPPLIER, scf("/api/scf/receivables/" + receivableId + "/confirmation"),
                key("confirm-as-supplier"), null, null, FORBIDDEN).body();
        step("B3'", "supplier tries to confirm on the buyer's behalf", "HTTP 403 "
                + impersonated.path("code").asString() + " (only the debtor may confirm)");

        var confirmed = api.post(BUYER, scf("/api/scf/receivables/" + receivableId + "/confirmation"), key("confirm"), null,
                null, OK).body();
        step("B4", "buyer confirms the debt (确权)", receivable.path("receivableNo").asString() + " "
                + confirmed.path("status").asString());

        String financings = "/api/scf/receivables/" + receivableId + "/financings";
        BigDecimal financed = receivableAmount.multiply(new BigDecimal("0.80")).setScale(2, RoundingMode.DOWN);
        var applied = api.post(SUPPLIER, scf(financings), key("apply"), Map.of("applicationRef", config.runId() + "-APP-1",
                "amount", financed.toPlainString()), null, CREATED).body();
        String financingId = applied.path("id").asString();
        String financingNo = applied.path("financingNo").asString();
        step("B5", "supplier applies for financing (80%)", financingNo + " " + financed.toPlainString() + ", "
                + applied.path("status").asString());

        var approved = api.post(FUNDER, scf(financings + "/" + financingId + "/approval"), key("approve"), null, null, OK)
                .body();
        step("B6", "financier approves", financingNo + " " + approved.path("status").asString());

        var prepared = api.post(FUNDER, scf(financings + "/" + financingId + "/disbursement-preparation"), key("prepare"),
                null, null, CREATED).body();
        step("B7", "financier prepares the disbursement", "confirmation " + prepared.path("id").asString()
                + " expires " + prepared.path("expiresAt").asString());

        var disbursed = api.post(scf("/api/scf/internal/receivables/" + receivableId + "/financings/" + financingId
                        + "/disbursement-confirmation"), key("disburse"),
                Map.of("confirmationId", prepared.path("id").asString()), config.operatorToken(), OK).body();
        step("B8", "operator confirms the payout (human in the loop)", financingNo + " "
                + disbursed.path("status").asString());

        var settled = api.post(FUNDER, scf(financings + "/" + financingId + "/settlement"), key("settle"), null, null, OK)
                .body();
        var closed = api.get(FUNDER, scf("/api/scf/receivables/" + receivableId), OK).body();
        step("B9", "buyer pays at maturity, financing settled", financingNo + " "
                + settled.path("status").asString() + ", " + receivable.path("receivableNo").asString() + " "
                + closed.path("status").asString());

        return new StoryDocs.ScfOutcome(orderNo, placed.path("quantity").asInt(),
                new BigDecimal(placed.path("unitPrice").asString()), placed.path("currency").asString(),
                receipt.path("id").asString(), receipt.path("receivedQuantity").asInt(), receivableId,
                receivableAmount, financingNo);
    }

    /**
     * The outbox delivers asynchronously; wait until the receivable is SETTLED on chain, both financing anchors
     * landed, and so did the anchors scf-core queued for its own reconciliation documents (T111).
     */
    void waitForLedger(String receivableNo, String financingNo, List<String> documentKeys) {
        Instant deadline = Instant.now().plus(config.ledgerWait());
        boolean done = poll(deadline, () -> {
            JsonNode history = api.get(ledger("/api/ledger/history/" + receivableNo), Set.of(200, 404)).body();
            boolean settled = history.isArray() && !history.isEmpty()
                    && "SETTLED".equals(history.get(history.size() - 1).path("to").asString());
            Set<String> keys = new java.util.HashSet<>();
            for (JsonNode m : succeeded()) {
                keys.add(m.path("businessKey").asString());
            }
            return settled && keys.contains(financingNo + ":DISBURSED") && keys.contains(financingNo + ":SETTLED")
                    && keys.containsAll(documentKeys);
        });
        if (!done) {
            throw new Api.DemoException("Ledger did not receive every scf-core change within " + config.ledgerWait()
                    + "; check the outbox (services/scf-core/README.md, To the ledger)");
        }
        step("B10", "outbox delivered to the ledger", receivableNo + " SETTLED on chain, " + financingNo
                + ":DISBURSED and :SETTLED anchored, order and receipt documents anchored by scf-core");
    }

    // ------------------------------------------------------------------ reconcile
    void reconcile(StoryDocs.ScfOutcome scf) {
        section("C. Four-way reconciliation (reconcile; originals anchored first, ADR-0013)");
        for (JsonNode d : awaitEventDocuments(scf)) {
            step("C1", "scf-core event -> " + d.path("docType").asString(), "recon:" + config.batchNo() + ":"
                    + d.path("docType").asString() + ":" + d.path("docNo").asString() + " from "
                    + d.path("sourceParty").asString() + " (anchored by scf-core)");
        }
        LocalDate day = LocalDate.now(ZoneOffset.UTC);
        List<ReconDocument> docs = StoryDocs.partyDocuments(config.batchNo(), scf, day);
        for (ReconDocument d : docs) {
            var anchored = api.post(ledger("/api/ledger/anchors"), null,
                    Map.of("businessKey", d.businessKey(), "hash", DocumentHashing.hash(d).toHex()), null, ACCEPTED)
                    .body();
            step("C1'", d.sourceParty() + " anchors and pushes " + d.docType(), d.businessKey() + " "
                    + anchored.path("status").asString() + " tx " + shortHash(anchored.path("txHash").asString("")));
        }
        submit(docs);
        JsonNode clean = runReconcile();
        step("C2", "reconcile the batch", clean.path("documentCount").asInt() + " documents, "
                + clean.path("discrepancyCount").asInt() + " discrepancies");
        if (clean.path("discrepancyCount").asInt() != 0) {
            throw new Api.DemoException("Expected a clean batch, got " + clean.path("discrepancies"));
        }

        section("C'. Tampering: the seller edits the anchored invoice afterwards (+10%)");
        ReconDocument tampered = StoryDocs.tamperedInvoice(docs.get(0));
        submit(List.of(tampered));
        step("C3", "seller resubmits " + tampered.docNo(), "amount " + docs.get(0).amount().toPlainString() + " -> "
                + tampered.amount().toPlainString() + " (not anchored)");
        JsonNode run = runReconcile();
        List<String> types = new ArrayList<>();
        long conflictId = -1;
        for (JsonNode d : run.path("discrepancies")) {
            types.add(d.path("type").asString());
            if ("CONFLICTING_VERSIONS".equals(d.path("type").asString())) {
                conflictId = d.path("id").asLong();
            }
        }
        step("C4", "reconcile again", run.path("discrepancyCount").asInt() + " discrepancies " + types);
        if (conflictId < 0) {
            throw new Api.DemoException("Expected CONFLICTING_VERSIONS after tampering, got " + types);
        }
        JsonNode arbitration = api.get(reconcileUri("/api/reconcile/discrepancies/" + conflictId + "/arbitration"),
                OK).body();
        step("C5", "arbitrate against the chain", "verdict " + arbitration.path("verdict").asString());
        for (JsonNode c : arbitration.path("documents")) {
            JsonNode doc = c.path("document");
            out.printf("       %-8s %-10s hash %s  on chain %s  -> %s%n", doc.path("docType").asString(),
                    doc.path("docNo").asString(), shortHash(c.path("recomputedHash").asString("")),
                    shortHash(c.path("onChainHash").asString("")), c.path("status").asString());
        }
        if (!"TAMPERED".equals(arbitration.path("verdict").asString())) {
            throw new Api.DemoException("Expected verdict TAMPERED, got " + arbitration.path("verdict"));
        }
    }

    /**
     * reconcile consumes scf-core's order events on its own (T111); wait until the order and the receipt of
     * this story are stored in the batch.
     */
    private List<JsonNode> awaitEventDocuments(StoryDocs.ScfOutcome scf) {
        Set<String> wanted = Set.of("ORDER:" + scf.orderNo(), "RECEIPT:GR-" + scf.receiptId());
        List<JsonNode> found = new ArrayList<>();
        boolean done = poll(Instant.now().plus(config.ledgerWait()), () -> {
            found.clear();
            JsonNode stored = api.get(reconcileUri("/api/reconcile/batches/" + encode(config.batchNo()) + "/documents"),
                    OK).body();
            for (JsonNode d : stored) {
                if (wanted.contains(d.path("docType").asString() + ":" + d.path("docNo").asString())) {
                    found.add(d);
                }
            }
            return found.size() == wanted.size();
        });
        if (!done) {
            throw new Api.DemoException("reconcile did not receive the order and receipt from scf-core's events within "
                    + config.ledgerWait() + "; check Kafka and the event outbox (services/scf-core/README.md)");
        }
        return found;
    }

    private void submit(List<ReconDocument> docs) {
        var body = Map.of("documents", docs.stream().map(P1Demo::documentBody).toList());
        api.post(reconcileUri("/api/reconcile/batches/" + encode(config.batchNo()) + "/documents"), null, body, null,
                CREATED);
    }

    private JsonNode runReconcile() {
        return api.post(reconcileUri("/api/reconcile/batches/" + encode(config.batchNo()) + "/runs"), null, null, null,
                CREATED).body();
    }

    static Map<String, Object> documentBody(ReconDocument d) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("docType", d.docType().name());
        m.put("docNo", d.docNo());
        m.put("sourceParty", d.sourceParty().name());
        m.put("orderNo", d.orderNo());
        m.put("invoiceNo", d.invoiceNo());
        m.put("quantity", d.quantity());
        m.put("amount", d.amount() == null ? null : d.amount().toPlainString());
        m.put("currency", d.currency());
        m.put("issuedOn", d.issuedOn() == null ? null : d.issuedOn().toString());
        return m;
    }

    // ------------------------------------------------------------------ ledger report
    void printLedger(String receivableId, String financingNo) {
        section("D. Ledger transactions of this story (in-memory chain unless the ledger runs in FISCO mode)");
        List<String> prefixes = List.of("IOT:" + config.iotEnv() + ":" + config.batchNo() + ":",
                "RCV-" + receivableId, financingNo + ":", "recon:" + config.batchNo() + ":");
        List<JsonNode> rows = new ArrayList<>();
        for (JsonNode m : succeeded()) {
            String key = m.path("businessKey").asString();
            if (prefixes.stream().anyMatch(p -> key.equals(p) || key.startsWith(p))) {
                rows.add(m);
            }
        }
        rows.sort(java.util.Comparator.comparingLong(m -> m.path("messageId").asLong()));
        if (chainMode == ChainMode.FISCO) {
            FiscoReceipts.verify(rows);
        }
        for (JsonNode m : rows) {
            String what = "STATE_CHANGE".equals(m.path("kind").asString())
                    ? m.path("from").asString() + "->" + m.path("to").asString()
                    : "hash " + shortHash(m.path("hash").asString(""));
            out.printf("  block %-4s tx %-8s %-50s %s%n", m.path("blockNumber").asString(""),
                    m.path("txHash").asString(""), m.path("businessKey").asString(), what);
        }
        out.println("  " + rows.size() + " transactions");
    }

    private JsonNode succeeded() {
        return api.get(ledger(FiscoReceipts.SUCCEEDED_MESSAGES), OK).body();
    }

    // ------------------------------------------------------------------ helpers
    private boolean poll(Instant deadline, BooleanSupplier condition) {
        while (true) {
            if (condition.getAsBoolean()) {
                return true;
            }
            if (Instant.now().isAfter(deadline)) {
                return false;
            }
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
    }

    private String key(String step) {
        return config.runId() + "-" + step;
    }

    private void section(String title) {
        out.println();
        out.println("== " + title);
    }

    private void step(String id, String what, String result) {
        out.printf("  [%-4s] %-50s %s%n", id, what, result);
    }

    /** Amounts arrive as JSON numbers ({@code 86.5}); show them the way an invoice does ({@code 86.50}). */
    static String money(JsonNode amount) {
        return new BigDecimal(amount.asString()).setScale(2, RoundingMode.UNNECESSARY).toPlainString();
    }

    static String shortHash(String hash) {
        String h = hash.startsWith("0x") ? hash.substring(2) : hash;
        return h.length() <= 12 ? h : h.substring(0, 12) + "…";
    }

    private URI scf(String path) {
        return config.scfUrl().resolve(path);
    }

    private URI reconcileUri(String path) {
        return config.reconcileUrl().resolve(path);
    }

    private URI ledger(String path) {
        return config.ledgerUrl().resolve(path);
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }
}
