package io.github.yitingzhiqi.trustscf.reconcile.document;

import io.github.yitingzhiqi.trustscf.reconcile.api.DocumentHashing;
import io.github.yitingzhiqi.trustscf.reconcile.api.ReconDocument;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

/**
 * Receives documents from their source parties. Idempotent by content: the same version submitted
 * again (a retry, or a resend by the source) returns the stored row with {@code created == false}.
 * The hash is always computed here from the fields; a client never supplies it.
 */
@Service
public class DocumentService {

    /** A stored version and whether this call stored it. */
    public record Submitted(StoredDocument document, boolean created) {
    }

    private final DocumentRepository documents;
    private final Clock clock;

    public DocumentService(DocumentRepository documents, Clock clock) {
        this.documents = documents;
        this.clock = clock;
    }

    /** Stores each document in turn; each insert stands alone, so a retry after a partial failure is safe. */
    public List<Submitted> submit(List<ReconDocument> batch) {
        var result = new ArrayList<Submitted>(batch.size());
        for (ReconDocument d : batch) {
            result.add(submit(d));
        }
        return result;
    }

    public Submitted submit(ReconDocument d) {
        String hash = DocumentHashing.hash(d).toHex();
        var existing = documents.findVersion(d.batchNo(), d.docType(), d.docNo(), hash);
        if (existing.isPresent()) {
            return new Submitted(existing.get(), false);
        }
        try {
            long id = documents.insert(d, hash, clock.instant());
            return new Submitted(new StoredDocument(id, d, hash), true);
        } catch (DuplicateKeyException raced) {
            // A concurrent request stored the same version between our read and insert.
            return new Submitted(documents.findVersion(d.batchNo(), d.docType(), d.docNo(), hash).orElseThrow(), false);
        }
    }
}
