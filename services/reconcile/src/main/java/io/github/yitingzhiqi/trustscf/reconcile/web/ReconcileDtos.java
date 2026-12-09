package io.github.yitingzhiqi.trustscf.reconcile.web;

import io.github.yitingzhiqi.trustscf.ledger.api.VerifyResult;
import io.github.yitingzhiqi.trustscf.reconcile.api.DocumentType;
import io.github.yitingzhiqi.trustscf.reconcile.api.ReconDocument;
import io.github.yitingzhiqi.trustscf.reconcile.api.SourceParty;
import io.github.yitingzhiqi.trustscf.reconcile.arbitration.Arbitration;
import io.github.yitingzhiqi.trustscf.reconcile.document.StoredDocument;
import io.github.yitingzhiqi.trustscf.reconcile.matching.DiscrepancyType;
import io.github.yitingzhiqi.trustscf.reconcile.run.StoredRun;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

/** HTTP request and response bodies. Amounts travel as strings with two decimals in responses. */
final class ReconcileDtos {

    static final int MAX_DOCUMENTS_PER_REQUEST = 500;

    private ReconcileDtos() {
    }

    record SubmitBody(@NotEmpty @Size(max = MAX_DOCUMENTS_PER_REQUEST) List<@Valid @NotNull DocumentBody> documents) {
    }

    /** One document as its source party issued it; the batch comes from the path. Rules: {@link ReconDocument}. */
    record DocumentBody(
            @NotNull DocumentType docType,
            @NotNull String docNo,
            @NotNull SourceParty sourceParty,
            String orderNo,
            String invoiceNo,
            Integer quantity,
            BigDecimal amount,
            String currency,
            LocalDate issuedOn) {

        ReconDocument toDocument(String batchNo) {
            return new ReconDocument(batchNo, docType, docNo, sourceParty, orderNo, invoiceNo, quantity, amount,
                    currency, issuedOn);
        }
    }

    /** A stored document version. {@code created} is false when this exact version was already stored. */
    record DocumentView(long id, String batchNo, DocumentType docType, String docNo, SourceParty sourceParty,
            String orderNo, String invoiceNo, Integer quantity, String amount, String currency, LocalDate issuedOn,
            String businessKey, String contentHash, Boolean created) {

        static DocumentView of(StoredDocument s, Boolean created) {
            ReconDocument d = s.document();
            return new DocumentView(s.id(), d.batchNo(), d.docType(), d.docNo(), d.sourceParty(), d.orderNo(),
                    d.invoiceNo(), d.quantity(), d.amount() == null ? null : d.amount().toPlainString(), d.currency(),
                    d.issuedOn(), d.businessKey(), s.contentHash(), created);
        }
    }

    /** A document as listed in a finding: enough to see who issued what. */
    record DocumentRef(long id, DocumentType docType, String docNo, SourceParty sourceParty, String contentHash) {

        static DocumentRef of(StoredDocument s) {
            return new DocumentRef(s.id(), s.document().docType(), s.document().docNo(), s.document().sourceParty(),
                    s.contentHash());
        }
    }

    record DiscrepancyView(long id, int seq, DiscrepancyType type, String orderNo, String invoiceNo,
            Integer quantityDiff, String amountDiff, String currency, List<DocumentRef> documents) {

        static DiscrepancyView of(StoredRun.Finding f) {
            var d = f.discrepancy();
            return new DiscrepancyView(f.id(), f.seq(), d.type(), d.orderNo(), d.invoiceNo(), d.quantityDiff(),
                    d.amountDiff() == null ? null : d.amountDiff().toPlainString(), d.currency(),
                    d.documents().stream().map(DocumentRef::of).toList());
        }
    }

    /** {@code replayed} is true when this input was already reconciled and the stored run is returned. */
    record RunView(long runId, String batchNo, String inputFingerprint, int documentCount, int discrepancyCount,
            Instant createdAt, Boolean replayed, List<DiscrepancyView> discrepancies) {

        static RunView of(StoredRun run, Boolean replayed) {
            return new RunView(run.id(), run.batchNo(), run.inputFingerprint(), run.documentCount(),
                    run.findings().size(), run.createdAt(), replayed,
                    run.findings().stream().map(DiscrepancyView::of).toList());
        }
    }

    record CheckedView(DocumentRef document, String businessKey, String recomputedHash, VerifyResult.Status status,
            String onChainHash) {

        static CheckedView of(Arbitration.Checked c) {
            return new CheckedView(DocumentRef.of(c.document()), c.businessKey(), c.recomputedHash(), c.status(),
                    c.onChainHash());
        }
    }

    record ArbitrationView(Arbitration.Verdict verdict, List<CheckedView> documents) {

        static ArbitrationView of(Arbitration a) {
            return new ArbitrationView(a.verdict(), a.documents().stream().map(CheckedView::of).toList());
        }
    }
}
