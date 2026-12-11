package io.github.yitingzhiqi.trustscf.riskagent.tool;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.yitingzhiqi.trustscf.common.ai.AgentToolException;
import io.github.yitingzhiqi.trustscf.riskagent.FakeHttp;
import io.github.yitingzhiqi.trustscf.riskagent.FakeHttp.Reply;
import io.github.yitingzhiqi.trustscf.riskagent.downstream.ReconcileApi;
import io.github.yitingzhiqi.trustscf.riskagent.scf.ScfCoreApi;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class ReconcileToolsTest {

    private FakeHttp reconcile;
    private FakeHttp scf;
    private ReconcileTools tools;

    @BeforeEach
    void setUp() {
        reconcile = new FakeHttp();
        scf = new FakeHttp();
        // In Shanghai it is already December 11.
        Clock clock = Clock.fixed(Instant.parse("2026-12-10T16:01:00Z"), ZoneOffset.UTC);
        tools = new ReconcileTools(TestClients.proxy(ReconcileApi.class, reconcile),
                TestClients.proxy(ScfCoreApi.class, scf), clock);
    }

    @AfterEach
    void tearDown() {
        reconcile.close();
        scf.close();
    }

    static String discrepancy(int id) {
        return """
                {"id":%d,"seq":%d,"type":"AMOUNT_MISMATCH","orderNo":"PO-41","invoiceNo":"INV-%d","quantityDiff":null,
                 "amountDiff":"-2000.00","currency":"CNY","documents":[
                   {"id":9,"docType":"INVOICE","docNo":"INV-%d","sourceParty":"SUPPLIER","contentHash":"ab"}]}
                """.formatted(id, id, id, id);
    }

    @Test
    void readsTheLatestRunAndCapsTheListedDiscrepancies() {
        List<String> items = new ArrayList<>();
        for (int i = 1; i <= 25; i++) {
            items.add(discrepancy(i));
        }
        reconcile.then(Reply.ok("""
                {"runId":5,"batchNo":"BATCH-001","inputFingerprint":"ff","documentCount":8,"discrepancyCount":25,
                 "createdAt":"2026-12-05T00:00:00Z","replayed":null,"discrepancies":[%s]}
                """.formatted(String.join(",", items))));

        ReconcileTools.Reconciliation run = tools.getLatestReconciliation("BATCH-001", null);

        assertThat(run.runId()).isEqualTo(5);
        assertThat(run.batchNo()).isEqualTo("BATCH-001");
        assertThat(run.documentCount()).isEqualTo(8);
        assertThat(run.asOfDate()).isNull();
        assertThat(run.receivableDueDate()).isNull();
        assertThat(run.notYetDueCount()).isNull();
        assertThat(scf.requests()).isEmpty();
        assertThat(run.discrepancyCount()).isEqualTo(25);
        assertThat(run.discrepancies()).hasSize(ReconcileTools.MAX_LISTED);
        assertThat(run.discrepancies().getFirst()).isEqualTo(new ReconcileTools.ToolDiscrepancy(1,
                "AMOUNT_MISMATCH", "PO-41", "INV-1", null, "-2000.00", "CNY",
                List.of(new ReconcileApi.DocumentRef("INVOICE", "INV-1", "SUPPLIER")), null));
        assertThat(run.createdAt()).isEqualTo("2026-12-05T00:00:00Z");
        assertThat(reconcile.requests().getFirst().path()).isEqualTo("/api/reconcile/batches/BATCH-001/runs/latest");
    }

    @ParameterizedTest
    @CsvSource({"2026-12-12, NOT_YET_DUE, 1", "2026-12-11, NOT_YET_DUE, 1", "2026-12-10, OVERDUE, 0"})
    void labelsOnlyMissingPaymentsForTheReceivableOrder(String dueDate, String expected, int count) {
        reconciliation(List.of(missingPayment(1, "PO-41"), missingPayment(2, "PO-42"), discrepancy(3)));
        receivable(dueDate);
        scf.then(Reply.ok("""
                {"id":"41","orderNo":"PO-41","batchNo":"BATCH-001","quantity":100,"paymentTermDays":90}
                """));

        var result = tools.getLatestReconciliation("BATCH-001", " 42 ");

        assertThat(result.asOfDate()).isEqualTo("2026-12-11");
        assertThat(result.receivableDueDate()).isEqualTo(dueDate);
        assertThat(result.notYetDueCount()).isEqualTo(count);
        assertThat(result.discrepancies()).extracting(ReconcileTools.ToolDiscrepancy::paymentDue)
                .containsExactly(expected, null, null);
        assertThat(scf.requests()).extracting(FakeHttp.Recorded::path)
                .containsExactly("/api/scf/receivables/42", "/api/scf/orders/41");
    }

    @Test
    void countsNotYetDueAcrossAllDiscrepancies() {
        List<String> items = new ArrayList<>();
        for (int i = 1; i <= 25; i++) {
            items.add(missingPayment(i, "PO-41"));
        }
        reconciliation(items);
        receivable("2026-12-11");
        scf.then(Reply.ok("""
                {"id":"41","orderNo":"PO-41","quantity":100,"paymentTermDays":90}
                """));

        var result = tools.getLatestReconciliation("BATCH-001", "42");

        assertThat(result.discrepancies()).hasSize(20);
        assertThat(result.notYetDueCount()).isEqualTo(25);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void marksAllMissingPaymentsUnknownWhenScfLookupFails(boolean orderLookupFails) {
        reconciliation(List.of(missingPayment(1, "PO-41"), missingPayment(2, "PO-42"), discrepancy(3)));
        if (orderLookupFails) {
            receivable("2026-12-12");
        }
        scf.then(new Reply(orderLookupFails ? 503 : 404, "{}"));

        var result = tools.getLatestReconciliation("BATCH-001", "42");

        assertThat(result.asOfDate()).isEqualTo("2026-12-11");
        assertThat(result.receivableDueDate()).isNull();
        assertThat(result.notYetDueCount()).isZero();
        assertThat(result.discrepancies()).extracting(ReconcileTools.ToolDiscrepancy::paymentDue)
                .containsExactly("UNKNOWN", "UNKNOWN", null);
        assertThat(scf.requests()).hasSize(orderLookupFails ? 2 : 1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "abc", "../42"})
    void invalidReceivableIdFailsBeforeAnyRequest(String id) {
        assertThatThrownBy(() -> tools.getLatestReconciliation("BATCH-001", id))
                .isInstanceOf(AgentToolException.class)
                .hasMessage("receivableId must be a decimal number string");
        assertThat(reconcile.requests()).isEmpty();
        assertThat(scf.requests()).isEmpty();
    }

    private void reconciliation(List<String> items) {
        reconcile.then(Reply.ok("""
                {"runId":5,"batchNo":"BATCH-001","documentCount":8,"discrepancyCount":%d,"discrepancies":[%s]}
                """.formatted(items.size(), String.join(",", items))));
    }

    private void receivable(String dueDate) {
        scf.then(Reply.ok(FakeHttp.RECEIVABLE_42.replace("2027-03-01", dueDate)));
    }

    private static String missingPayment(int id, String orderNo) {
        return discrepancy(id).replace("AMOUNT_MISMATCH", "MISSING_PAYMENT").replace("PO-41", orderNo);
    }

    @Test
    void aBatchNeverReconciledIsNotFound() {
        reconcile.then(new Reply(404, "{}"));
        assertThatThrownBy(() -> tools.getLatestReconciliation("BATCH-002", "42"))
                .hasMessage("reconciliation of batch BATCH-002 not found");
        assertThat(scf.requests()).isEmpty();
    }

    @Test
    void arbitrationReturnsTheVerdictPerDocument() {
        reconcile.then(Reply.ok("""
                {"verdict":"TAMPERED","documents":[
                  {"document":{"id":9,"docType":"INVOICE","docNo":"INV-1","sourceParty":"SUPPLIER","contentHash":"ab"},
                   "businessKey":"RECON:dev:INVOICE:INV-1","recomputedHash":"ab","status":"MISMATCH","onChainHash":"cd"}]}
                """));

        ReconcileApi.ArbitrationView view = tools.arbitrateDiscrepancy("7");

        assertThat(view.verdict()).isEqualTo("TAMPERED");
        assertThat(view.documents().getFirst().status()).isEqualTo("MISMATCH");
        assertThat(reconcile.requests().getFirst().path()).isEqualTo("/api/reconcile/discrepancies/7/arbitration");
    }

    @Test
    void malformedInputNeverReachesReconcile() {
        assertThatThrownBy(() -> tools.getLatestReconciliation("../runs/1", null)).hasMessageStartingWith("batchNo must match");
        assertThatThrownBy(() -> tools.arbitrateDiscrepancy("7; drop")).hasMessage(
                "discrepancyId must be a decimal number string");
        assertThat(reconcile.requests()).isEmpty();
    }

    @Test
    void reconcileFailuresAreTemporary() {
        reconcile.then(new Reply(500, "{\"detail\":\"jdbc:mysql://10.0.0.3 refused\"}"));
        assertThatThrownBy(() -> tools.arbitrateDiscrepancy("7"))
                .hasMessage("reconcile is temporarily unavailable; try later");
    }
}
