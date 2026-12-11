package io.github.yitingzhiqi.trustscf.reconcile;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.yitingzhiqi.trustscf.reconcile.api.DocumentHashing;
import io.github.yitingzhiqi.trustscf.reconcile.api.DocumentType;
import io.github.yitingzhiqi.trustscf.reconcile.api.ReconDocument;
import io.github.yitingzhiqi.trustscf.reconcile.api.SourceParty;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The whole service on a real MySQL 8.4 against a {@link FakeLedger}: document submission and run
 * idempotency (also under concurrency), every discrepancy reaching the API with its source parties,
 * and arbitration of tampered, conflicting and unanchored documents.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "trustscf.reconcile.scf-events.enabled=false") // no broker here; see ReconcileEventsIT
@Import(TestContainersConfig.class)
class ReconcileIT {

    private static final FakeLedger LEDGER = new FakeLedger();
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @DynamicPropertySource
    static void ledger(DynamicPropertyRegistry registry) {
        registry.add("trustscf.reconcile.ledger.base-url", LEDGER::baseUrl);
    }

    @AfterAll
    static void stopLedger() {
        LEDGER.close();
    }

    @LocalServerPort
    int port;

    private RestClient http;
    private String batch;

    @BeforeEach
    void setUp() {
        http = RestClient.builder().baseUrl("http://127.0.0.1:" + port)
                .defaultStatusHandler(status -> true, (request, response) -> { })
                .build();
        batch = "B-" + UUID.randomUUID().toString().substring(0, 8);
        LEDGER.setDown(false);
    }

    // ---- helpers ---------------------------------------------------------------------------------

    private ReconDocument order(String no, int quantity, String amount) {
        return new ReconDocument(batch, DocumentType.ORDER, no, SourceParty.BUYER, no, null, quantity,
                new BigDecimal(amount), "CNY", null);
    }

    private ReconDocument receipt(String no, String orderNo, int quantity) {
        return new ReconDocument(batch, DocumentType.RECEIPT, no, SourceParty.LOGISTICS, orderNo, null, quantity,
                null, null, null);
    }

    private ReconDocument invoice(String no, String orderNo, int quantity, String amount) {
        return new ReconDocument(batch, DocumentType.INVOICE, no, SourceParty.SELLER, orderNo, null, quantity,
                new BigDecimal(amount), "CNY", null);
    }

    private ReconDocument payment(String no, String invoiceNo, String amount) {
        return new ReconDocument(batch, DocumentType.PAYMENT, no, SourceParty.FINANCIER, null, invoiceNo, null,
                new BigDecimal(amount), "CNY", null);
    }

    private List<ReconDocument> chain(String n) {
        return List.of(order("PO-" + n, 100, "1000.00"), receipt("GR-" + n, "PO-" + n, 100),
                invoice("INV-" + n, "PO-" + n, 100, "1000.00"), payment("PAY-" + n, "INV-" + n, "1000.00"));
    }

    private static void anchor(ReconDocument d) {
        LEDGER.anchor(d.businessKey(), DocumentHashing.hash(d).toHex());
    }

    private static Map<String, Object> body(ReconDocument d) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("docType", d.docType());
        m.put("docNo", d.docNo());
        m.put("sourceParty", d.sourceParty());
        m.put("orderNo", d.orderNo());
        m.put("invoiceNo", d.invoiceNo());
        m.put("quantity", d.quantity());
        m.put("amount", d.amount() == null ? null : d.amount().toPlainString());
        m.put("currency", d.currency());
        return m;
    }

    private ResponseEntity<JsonNode> submit(List<ReconDocument> docs) {
        return exchange(http.post().uri("/api/reconcile/batches/{b}/documents", batch)
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("documents", docs.stream().map(ReconcileIT::body).toList())));
    }

    private ResponseEntity<JsonNode> run() {
        return exchange(http.post().uri("/api/reconcile/batches/{b}/runs", batch));
    }

    private ResponseEntity<JsonNode> get(String uri, Object... vars) {
        return exchange(http.get().uri(uri, vars));
    }

    private static ResponseEntity<JsonNode> exchange(RestClient.RequestHeadersSpec<?> spec) {
        ResponseEntity<String> raw = spec.retrieve().toEntity(String.class);
        JsonNode node = raw.getBody() == null ? JSON.nullNode() : JSON.readTree(raw.getBody());
        return ResponseEntity.status(raw.getStatusCode()).body(node);
    }

    private static JsonNode finding(JsonNode run, String type) {
        for (JsonNode d : run.get("discrepancies")) {
            if (d.get("type").asString().equals(type)) {
                return d;
            }
        }
        throw new AssertionError("No " + type + " in " + run);
    }

    // ---- tests -----------------------------------------------------------------------------------

    @Test
    void submittingTheSameDocumentsAgainChangesNothing() {
        var first = submit(chain("1"));
        assertThat(first.getStatusCode().value()).isEqualTo(201);
        assertThat(first.getBody()).hasSize(4).allSatisfy(d -> assertThat(d.get("created").asBoolean()).isTrue());

        var again = submit(chain("1"));
        assertThat(again.getStatusCode().value()).isEqualTo(200);
        assertThat(again.getBody()).allSatisfy(d -> assertThat(d.get("created").asBoolean()).isFalse());
        assertThat(again.getBody().get(0).get("id").asLong()).isEqualTo(first.getBody().get(0).get("id").asLong());
        assertThat(again.getBody().get(2).get("businessKey").asString())
                .isEqualTo("recon:" + batch + ":INVOICE:INV-1");
        assertThat(get("/api/reconcile/batches/{b}/documents", batch).getBody()).hasSize(4);
    }

    @Test
    void runIsIdempotentForUnchangedInputAndNewForChangedInput() {
        submit(chain("1"));
        var first = run();
        assertThat(first.getStatusCode().value()).isEqualTo(201);
        assertThat(first.getBody().get("discrepancyCount").asInt()).isZero();

        var replay = run();
        assertThat(replay.getStatusCode().value()).isEqualTo(200);
        assertThat(replay.getBody().get("replayed").asBoolean()).isTrue();
        assertThat(replay.getBody().get("runId").asLong()).isEqualTo(first.getBody().get("runId").asLong());

        submit(List.of(order("PO-2", 10, "50.00")));
        var changed = run();
        assertThat(changed.getStatusCode().value()).isEqualTo(201);
        assertThat(changed.getBody().get("runId").asLong()).isNotEqualTo(first.getBody().get("runId").asLong());
        assertThat(changed.getBody().get("discrepancyCount").asInt()).isEqualTo(2);
        assertThat(get("/api/reconcile/batches/{b}/runs/latest", batch).getBody().get("runId").asLong())
                .isEqualTo(changed.getBody().get("runId").asLong());
    }

    @Test
    void concurrentRunsOfTheSameInputProduceOneRun() throws Exception {
        var docs = new ArrayList<ReconDocument>();
        for (int i = 1; i <= 10; i++) {
            docs.addAll(chain(Integer.toString(i)));
        }
        submit(docs);
        int threads = 8;
        var start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            var futures = new ArrayList<Future<ResponseEntity<JsonNode>>>();
            for (int i = 0; i < threads; i++) {
                Callable<ResponseEntity<JsonNode>> call = () -> {
                    start.await();
                    return run();
                };
                futures.add(pool.submit(call));
            }
            start.countDown();
            Set<Long> runIds = new HashSet<>();
            int created = 0;
            for (var f : futures) {
                var response = f.get();
                runIds.add(response.getBody().get("runId").asLong());
                created += response.getStatusCode().value() == 201 ? 1 : 0;
            }
            assertThat(runIds).hasSize(1);
            assertThat(created).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
    }

    /** The US-3 story: originals anchored, then differences injected, then reconciled and arbitrated. */
    @Test
    void discrepanciesCarrySourcePartiesAndArbitrationNamesTheTamperedRecord() {
        var originals = new ArrayList<ReconDocument>();
        for (int i = 1; i <= 4; i++) {
            originals.addAll(chain(Integer.toString(i)));
        }
        originals.forEach(ReconcileIT::anchor);

        var received = new ArrayList<>(originals);
        // 1: the seller's system raised the invoice amount after anchoring.
        received.replaceAll(d -> d.docNo().equals("INV-1") ? invoice("INV-1", "PO-1", 100, "1200.00") : d);
        // 2: the goods receipt never arrived.
        received.removeIf(d -> d.docNo().equals("GR-2"));
        // 3: a second payment that was never anchored.
        received.add(payment("PAY-3-DUP", "INV-3", "1000.00"));
        // 4: two versions of the same payment, one genuine.
        received.add(payment("PAY-4", "INV-4", "10.00"));
        submit(received);

        var run = run().getBody();
        assertThat(run.get("discrepancies")).extracting(d -> d.get("type").asString()).containsExactly(
                "CONFLICTING_VERSIONS", "INVOICE_AMOUNT_MISMATCH", "MISSING_RECEIPT", "PAYMENT_AMOUNT_MISMATCH",
                "DUPLICATE_PAYMENT");

        JsonNode amount = finding(run, "INVOICE_AMOUNT_MISMATCH");
        assertThat(amount.get("amountDiff").asString()).isEqualTo("200.00");
        assertThat(amount.get("documents")).extracting(d -> d.get("sourceParty").asString() + ":"
                + d.get("docNo").asString()).containsExactly("BUYER:PO-1", "SELLER:INV-1");
        var verdict = get("/api/reconcile/discrepancies/{id}/arbitration", amount.get("id").asLong()).getBody();
        assertThat(verdict.get("verdict").asString()).isEqualTo("TAMPERED");
        assertThat(verdict.get("documents")).extracting(d -> d.get("status").asString())
                .containsExactly("MATCH", "MISMATCH");

        JsonNode duplicate = finding(run, "DUPLICATE_PAYMENT");
        assertThat(get("/api/reconcile/discrepancies/{id}/arbitration", duplicate.get("id").asLong()).getBody()
                .get("verdict").asString()).isEqualTo("UNDECIDABLE");

        var conflict = get("/api/reconcile/batches/{b}/documents/PAYMENT/PAY-4/arbitration", batch).getBody();
        assertThat(conflict.get("verdict").asString()).isEqualTo("TAMPERED");
        assertThat(conflict.get("documents")).extracting(d -> d.get("status").asString())
                .containsExactlyInAnyOrder("MATCH", "MISMATCH");

        JsonNode missing = finding(run, "MISSING_RECEIPT");
        var clean = get("/api/reconcile/discrepancies/{id}/arbitration", missing.get("id").asLong()).getBody();
        assertThat(clean.get("verdict").asString()).isEqualTo("AUTHENTIC");
    }

    @Test
    void ledgerOutageAnswers503AndEverythingElseKeepsWorking() {
        submit(List.of(order("PO-1", 1, "1.00")));
        long id = run().getBody().get("discrepancies").get(0).get("id").asLong();
        LEDGER.setDown(true);
        var response = get("/api/reconcile/discrepancies/{id}/arbitration", id);
        assertThat(response.getStatusCode().value()).isEqualTo(503);
        assertThat(response.getBody().get("code").asString()).isEqualTo("RECON.LEDGER_UNAVAILABLE");
        assertThat(run().getStatusCode().value()).isEqualTo(200);
    }

    @Test
    void invalidInputIsRejected() {
        var receiptWithAmount = new LinkedHashMap<>(body(receipt("GR-1", "PO-1", 1)));
        receiptWithAmount.put("amount", "1.00");
        var response = exchange(http.post().uri("/api/reconcile/batches/{b}/documents", batch)
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("documents", List.of(receiptWithAmount))));
        assertThat(response.getStatusCode().value()).isEqualTo(400);
        assertThat(response.getBody().get("code").asString()).isEqualTo("COMMON.VALIDATION_FAILED");

        assertThat(exchange(http.post().uri("/api/reconcile/batches/bad:batch/runs")).getStatusCode().value())
                .isEqualTo(400);
        var empty = run();
        assertThat(empty.getStatusCode().value()).isEqualTo(404);
        assertThat(empty.getBody().get("code").asString()).isEqualTo("RECON.BATCH_NOT_FOUND");
        assertThat(get("/api/reconcile/discrepancies/{id}/arbitration", Long.MAX_VALUE).getStatusCode().value())
                .isEqualTo(404);
    }
}
