package io.github.yitingzhiqi.trustscf.reconcile.arbitration;

import io.github.yitingzhiqi.trustscf.common.core.error.BusinessException;
import io.github.yitingzhiqi.trustscf.ledger.api.Digest;
import io.github.yitingzhiqi.trustscf.ledger.api.LedgerUnavailableException;
import io.github.yitingzhiqi.trustscf.ledger.api.VerifyResult;
import io.github.yitingzhiqi.trustscf.reconcile.ReconcileErrorCode;
import io.github.yitingzhiqi.trustscf.reconcile.api.DocumentHashing;
import io.github.yitingzhiqi.trustscf.reconcile.api.DocumentType;
import io.github.yitingzhiqi.trustscf.reconcile.document.DocumentRepository;
import io.github.yitingzhiqi.trustscf.reconcile.document.StoredDocument;
import io.github.yitingzhiqi.trustscf.reconcile.run.RunRepository;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Decides which side of a dispute matches the chain. For every document involved it recomputes the
 * canonical hash from the stored fields (never trusting the stored hash column, which could have
 * been edited together with the fields) and asks the ledger to compare it with the anchor under
 * {@code recon:<batch>:<type>:<docNo>}.
 *
 * <p>Verdict: any MISMATCH means TAMPERED (the mismatching documents were changed after their
 * source anchored them); otherwise any NOT_ANCHORED means UNDECIDABLE; otherwise AUTHENTIC.
 * Read-only and therefore naturally idempotent; nothing is stored.
 */
@Service
public class ArbitrationService {

    private static final Logger log = LoggerFactory.getLogger(ArbitrationService.class);

    private final LedgerVerifier ledger;
    private final RunRepository runs;
    private final DocumentRepository documents;

    public ArbitrationService(LedgerVerifier ledger, RunRepository runs, DocumentRepository documents) {
        this.ledger = ledger;
        this.runs = runs;
        this.documents = documents;
    }

    /** Arbitrates every document involved in one finding of a run. */
    public Arbitration forDiscrepancy(long discrepancyId) {
        List<StoredDocument> involved = runs.findingDocuments(discrepancyId);
        if (involved.isEmpty()) {
            throw new BusinessException(ReconcileErrorCode.DISCREPANCY_NOT_FOUND);
        }
        return arbitrate(involved);
    }

    /** Arbitrates every stored version of one document number. */
    public Arbitration forDocument(String batchNo, DocumentType type, String docNo) {
        List<StoredDocument> versions = documents.findVersions(batchNo, type, docNo);
        if (versions.isEmpty()) {
            throw new BusinessException(ReconcileErrorCode.DOCUMENT_NOT_FOUND);
        }
        return arbitrate(versions);
    }

    public Arbitration arbitrate(List<StoredDocument> involved) {
        var checked = new ArrayList<Arbitration.Checked>(involved.size());
        for (StoredDocument s : involved) {
            Digest recomputed = DocumentHashing.hash(s.document());
            if (!recomputed.toHex().equals(s.contentHash())) {
                // The row's fields no longer produce the hash stored at receipt: it was edited in the database.
                log.warn("Stored hash of reconcile document {} no longer matches its fields", s.id());
            }
            VerifyResult result;
            try {
                result = ledger.verify(DocumentHashing.businessKey(s.document()), recomputed);
            } catch (LedgerUnavailableException e) {
                log.warn("Ledger verification failed for reconcile document {}: {}", s.id(), e.getMessage());
                throw new BusinessException(ReconcileErrorCode.LEDGER_UNAVAILABLE);
            }
            checked.add(new Arbitration.Checked(s, s.document().businessKey(), recomputed.toHex(), result.status(),
                    result.onChain().map(Digest::toHex).orElse(null)));
        }
        return new Arbitration(verdict(checked), checked);
    }

    static Arbitration.Verdict verdict(List<Arbitration.Checked> checked) {
        if (checked.stream().anyMatch(c -> c.status() == VerifyResult.Status.MISMATCH)) {
            return Arbitration.Verdict.TAMPERED;
        }
        if (checked.stream().anyMatch(c -> c.status() == VerifyResult.Status.NOT_ANCHORED)) {
            return Arbitration.Verdict.UNDECIDABLE;
        }
        return Arbitration.Verdict.AUTHENTIC;
    }
}
