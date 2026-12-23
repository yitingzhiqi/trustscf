package io.github.yitingzhiqi.trustscf.reconcile;

import io.github.yitingzhiqi.trustscf.common.apidoc.ApiDocs;
import org.junit.jupiter.api.Test;

/** docs/api/reconcile.json matches the controllers (T613, ADR-0037); `make api-docs` rewrites it. */
class OpenApiDocsTest {

    @Test
    void committedDocumentMatchesControllers() {
        ApiDocs.forService("reconcile", ReconcileApplication.class)
                .title("Reconcile: four-party reconciliation")
                .description("""
                        Compares the documents that buyer, seller, logistics company and financier hold about one shipment batch,
                        reports every difference, and uses the chain to tell which document was altered.
                        
                        Writes need no `Idempotency-Key`: a document version and a run are identified by their content.""")
                .verify();
    }
}
