package io.github.yitingzhiqi.trustscf.riskagent.tool;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.yitingzhiqi.trustscf.riskagent.FakeHttp;
import io.github.yitingzhiqi.trustscf.riskagent.FakeHttp.Reply;
import io.github.yitingzhiqi.trustscf.riskagent.downstream.ReconcileApi;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class ReconcileToolsTest {

    private FakeHttp reconcile;
    private ReconcileTools tools;

    @BeforeEach
    void setUp() {
        reconcile = new FakeHttp();
        tools = new ReconcileTools(TestClients.proxy(ReconcileApi.class, reconcile));
    }

    @AfterEach
    void tearDown() {
        reconcile.close();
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

        ReconcileTools.Reconciliation run = tools.getLatestReconciliation("BATCH-001");

        assertThat(run.discrepancyCount()).isEqualTo(25);
        assertThat(run.discrepancies()).hasSize(ReconcileTools.MAX_LISTED);
        assertThat(run.discrepancies().getFirst().documents().getFirst().docType()).isEqualTo("INVOICE");
        assertThat(run.createdAt()).isEqualTo("2026-12-05T00:00:00Z");
        assertThat(reconcile.requests().getFirst().path()).isEqualTo("/api/reconcile/batches/BATCH-001/runs/latest");
    }

    @Test
    void aBatchNeverReconciledIsNotFound() {
        reconcile.then(new Reply(404, "{}"));
        assertThatThrownBy(() -> tools.getLatestReconciliation("BATCH-002"))
                .hasMessage("reconciliation of batch BATCH-002 not found");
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
        assertThatThrownBy(() -> tools.getLatestReconciliation("../runs/1")).hasMessageStartingWith("batchNo must match");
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
