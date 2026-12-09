package io.github.yitingzhiqi.trustscf.reconcile.run;

import io.github.yitingzhiqi.trustscf.common.core.error.BusinessException;
import io.github.yitingzhiqi.trustscf.reconcile.ReconcileErrorCode;
import io.github.yitingzhiqi.trustscf.reconcile.document.DocumentRepository;
import io.github.yitingzhiqi.trustscf.reconcile.document.StoredDocument;
import io.github.yitingzhiqi.trustscf.reconcile.matching.Discrepancy;
import io.github.yitingzhiqi.trustscf.reconcile.matching.Reconciler;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.util.HexFormat;
import java.util.List;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Runs reconciliation for a batch. Idempotent by input: the run is keyed by the batch and a
 * fingerprint of every document version in it, so running again on unchanged input (a retry, a
 * double click, two operators at once) returns the existing run, and only new or changed documents
 * produce a new one. Old runs stay as history.
 */
@Service
public class ReconcileService {

    /** The run and whether this call found it already stored. */
    public record Outcome(StoredRun run, boolean replayed) {
    }

    private final DocumentRepository documents;
    private final RunRepository runs;
    private final TransactionTemplate tx;
    private final Clock clock;
    private final Reconciler reconciler = new Reconciler();

    public ReconcileService(DocumentRepository documents, RunRepository runs, TransactionTemplate tx, Clock clock) {
        this.documents = documents;
        this.runs = runs;
        this.tx = tx;
        this.clock = clock;
    }

    public Outcome run(String batchNo) {
        List<StoredDocument> input = documents.findByBatch(batchNo);
        if (input.isEmpty()) {
            throw new BusinessException(ReconcileErrorCode.BATCH_NOT_FOUND);
        }
        String fingerprint = fingerprint(input);
        var existing = runs.findByFingerprint(batchNo, fingerprint);
        if (existing.isPresent()) {
            return new Outcome(existing.get(), true);
        }
        List<Discrepancy> findings = reconciler.reconcile(input);
        try {
            Long id = tx.execute(status -> runs.insert(batchNo, fingerprint, input.size(), findings, clock.instant()));
            return new Outcome(runs.findById(id).orElseThrow(), false);
        } catch (DuplicateKeyException raced) {
            // Another request reconciled the same input between our read and insert.
            return new Outcome(runs.findByFingerprint(batchNo, fingerprint).orElseThrow(), true);
        }
    }

    public StoredRun find(long runId) {
        return runs.findById(runId).orElseThrow(() -> new BusinessException(ReconcileErrorCode.RUN_NOT_FOUND));
    }

    public StoredRun latest(String batchNo) {
        return runs.findLatest(batchNo).orElseThrow(() -> new BusinessException(ReconcileErrorCode.RUN_NOT_FOUND));
    }

    /** SHA-256 over "TYPE:docNo:hash" lines, sorted, so arrival order does not matter. */
    static String fingerprint(List<StoredDocument> input) {
        String lines = input.stream()
                .map(s -> s.document().docType().name() + ":" + s.document().docNo() + ":" + s.contentHash() + "\n")
                .sorted()
                .reduce("", String::concat);
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(lines.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is mandatory in every JDK", e);
        }
    }
}
