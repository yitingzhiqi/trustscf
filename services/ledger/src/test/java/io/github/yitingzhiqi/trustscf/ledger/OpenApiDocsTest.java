package io.github.yitingzhiqi.trustscf.ledger;

import io.github.yitingzhiqi.trustscf.common.apidoc.ApiDocs;
import io.github.yitingzhiqi.trustscf.ledger.web.Operator;
import org.junit.jupiter.api.Test;

/** docs/api/ledger.json matches the controllers (T613, ADR-0037); `make api-docs` rewrites it. */
class OpenApiDocsTest {

    @Test
    void committedDocumentMatchesControllers() {
        ApiDocs.forService("ledger", LedgerServiceApplication.class)
                .title("Ledger: anchoring on the consortium chain")
                .description("""
                        Writes hashes and receivable state changes to the FISCO BCOS chain and reads them back.
                        Only hashes, states and key events go on chain, never the originals.
                        
                        Writes are stored first and sent afterwards, so they are accepted while the chain is down.
                        Reads ask the chain directly.
                        
                        Messages the ledger gave up on are handled by an OPERATOR under `/api/ledger/ops`.""")
                .resolvedArgument(Operator.class)
                // Message status for other services, refused by gateway-edge.
                .hide("/api/ledger/internal/**")
                .verify();
    }
}
