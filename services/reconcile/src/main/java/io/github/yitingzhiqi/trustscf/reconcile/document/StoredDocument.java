package io.github.yitingzhiqi.trustscf.reconcile.document;

import io.github.yitingzhiqi.trustscf.reconcile.api.ReconDocument;
import java.util.Objects;

/**
 * One stored version of a document. {@code contentHash} is the canonical hash computed when it was
 * received; arbitration recomputes it from the fields rather than trusting this column.
 */
public record StoredDocument(long id, ReconDocument document, String contentHash) {

    public StoredDocument {
        Objects.requireNonNull(document, "document");
        Objects.requireNonNull(contentHash, "contentHash");
    }
}
