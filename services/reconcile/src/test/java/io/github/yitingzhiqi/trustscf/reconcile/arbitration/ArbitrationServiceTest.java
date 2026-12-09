package io.github.yitingzhiqi.trustscf.reconcile.arbitration;

import static io.github.yitingzhiqi.trustscf.reconcile.Docs.invoice;
import static io.github.yitingzhiqi.trustscf.reconcile.Docs.order;
import static io.github.yitingzhiqi.trustscf.reconcile.Docs.payment;
import static io.github.yitingzhiqi.trustscf.reconcile.Docs.stored;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import io.github.yitingzhiqi.trustscf.common.core.error.BusinessException;
import io.github.yitingzhiqi.trustscf.ledger.api.BusinessKey;
import io.github.yitingzhiqi.trustscf.ledger.api.Digest;
import io.github.yitingzhiqi.trustscf.ledger.api.LedgerUnavailableException;
import io.github.yitingzhiqi.trustscf.ledger.api.VerifyResult;
import io.github.yitingzhiqi.trustscf.reconcile.ReconcileErrorCode;
import io.github.yitingzhiqi.trustscf.reconcile.api.DocumentHashing;
import io.github.yitingzhiqi.trustscf.reconcile.api.ReconDocument;
import io.github.yitingzhiqi.trustscf.reconcile.document.DocumentRepository;
import io.github.yitingzhiqi.trustscf.reconcile.document.StoredDocument;
import io.github.yitingzhiqi.trustscf.reconcile.run.RunRepository;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class ArbitrationServiceTest {

    /** In-memory chain: key -> anchored hash. */
    private final Map<BusinessKey, Digest> chain = new HashMap<>();
    private boolean down;
    private final LedgerVerifier ledger = (key, hash) -> {
        if (down) {
            throw new LedgerUnavailableException("down", null);
        }
        return VerifyResult.compare(hash, Optional.ofNullable(chain.get(key)));
    };
    private final ArbitrationService service =
            new ArbitrationService(ledger, mock(RunRepository.class), mock(DocumentRepository.class));

    private void anchor(ReconDocument d) {
        chain.put(DocumentHashing.businessKey(d), DocumentHashing.hash(d));
    }

    @Test
    void tamperedInvoiceIsIdentifiedAgainstAnAuthenticOrder() {
        var order = order("PO-1", 100, "1000.00");
        var original = invoice("INV-1", "PO-1", 100, "1000.00");
        anchor(order);
        anchor(original);
        var altered = invoice("INV-1", "PO-1", 100, "1200.00");

        var result = service.arbitrate(List.of(stored(order), stored(altered)));

        assertThat(result.verdict()).isEqualTo(Arbitration.Verdict.TAMPERED);
        assertThat(result.documents()).extracting(Arbitration.Checked::status)
                .containsExactly(VerifyResult.Status.MATCH, VerifyResult.Status.MISMATCH);
        var invoiceLine = result.documents().get(1);
        assertThat(invoiceLine.businessKey()).isEqualTo("recon:B-TEST:INVOICE:INV-1");
        assertThat(invoiceLine.onChainHash()).isEqualTo(DocumentHashing.hash(original).toHex());
        assertThat(invoiceLine.recomputedHash()).isEqualTo(DocumentHashing.hash(altered).toHex());
    }

    @Test
    void ofTwoConflictingVersionsTheAnchoredOneWins() {
        var genuine = payment("PAY-1", "INV-1", "1000.00");
        anchor(genuine);
        var result = service.arbitrate(List.of(stored(payment("PAY-1", "INV-1", "100.00")), stored(genuine)));
        assertThat(result.verdict()).isEqualTo(Arbitration.Verdict.TAMPERED);
        assertThat(result.documents()).extracting(Arbitration.Checked::status)
                .containsExactly(VerifyResult.Status.MISMATCH, VerifyResult.Status.MATCH);
    }

    @Test
    void allMatchingMeansAGenuineBusinessDifference() {
        var order = order("PO-1", 100, "1000.00");
        var invoice = invoice("INV-1", "PO-1", 100, "1200.00");
        anchor(order);
        anchor(invoice);
        assertThat(service.arbitrate(List.of(stored(order), stored(invoice))).verdict())
                .isEqualTo(Arbitration.Verdict.AUTHENTIC);
    }

    @Test
    void anUnanchoredDocumentMakesItUndecidable() {
        var invoice = invoice("INV-1", "PO-1", 100, "1000.00");
        anchor(invoice);
        var duplicate = payment("PAY-1-DUP", "INV-1", "1000.00");
        var result = service.arbitrate(List.of(stored(invoice), stored(duplicate)));
        assertThat(result.verdict()).isEqualTo(Arbitration.Verdict.UNDECIDABLE);
        assertThat(result.documents().get(1).status()).isEqualTo(VerifyResult.Status.NOT_ANCHORED);
        assertThat(result.documents().get(1).onChainHash()).isNull();
    }

    @Test
    void hashIsRecomputedFromTheFieldsNotTakenFromTheStoredColumn() {
        var original = invoice("INV-1", "PO-1", 100, "1000.00");
        anchor(original);
        // Someone edited the amount in the database and copied the old hash into the hash column.
        var edited = new StoredDocument(99, invoice("INV-1", "PO-1", 100, "1200.00"),
                DocumentHashing.hash(original).toHex());
        assertThat(service.arbitrate(List.of(edited)).verdict()).isEqualTo(Arbitration.Verdict.TAMPERED);
    }

    @Test
    void ledgerOutageIsReportedAsUnavailable() {
        down = true;
        assertThatThrownBy(() -> service.arbitrate(List.of(stored(order("PO-1", 1, "1.00")))))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.errorCode()).isEqualTo(ReconcileErrorCode.LEDGER_UNAVAILABLE));
    }
}
