package io.github.yitingzhiqi.trustscf.scf;

import io.github.yitingzhiqi.trustscf.common.apidoc.ApiDocs;
import io.github.yitingzhiqi.trustscf.scf.access.Caller;
import org.junit.jupiter.api.Test;

/** docs/api/scf-core.json matches the controllers (T613, ADR-0037); `make api-docs` rewrites it. */
class OpenApiDocsTest {

    @Test
    void committedDocumentMatchesControllers() {
        ApiDocs.forService("scf-core", ScfCoreApplication.class)
                .title("SCF Core: orders, receivables, financing")
                .description("""
                        Purchase orders, goods receipts, receivables and financings, each with its own state machine.
                        Usual order of calls: place order, ship, receive (creates the receivable), confirm receivable,
                        apply for financing, approve, prepare disbursement, settle.
                        
                        Funds are released only by an operator, on an internal endpoint that gateway-edge does not expose.
                        Every business write needs an `Idempotency-Key`; a replayed answer carries `Idempotent-Replayed: true`.
                        Ids are 64-bit numbers sent as strings.
                        
                        Outbox messages the ledger refused are handled by an OPERATOR under `/api/scf/ops`.""")
                .resolvedArgument(Caller.class)
                // Disbursement confirmation: operator token, refused by gateway-edge.
                .hide("/api/scf/internal/**")
                .verify();
    }
}
