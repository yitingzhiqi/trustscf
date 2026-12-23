package io.github.yitingzhiqi.trustscf.riskagent;

import io.github.yitingzhiqi.trustscf.common.apidoc.ApiDocs;
import org.junit.jupiter.api.Test;

/** docs/api/risk-agent.json matches the controllers (T613, ADR-0037); `make api-docs` rewrites it. */
class OpenApiDocsTest {

    @Test
    void committedDocumentMatchesControllers() {
        ApiDocs.forService("risk-agent", RiskAgentApplication.class)
                .title("Risk Agent: financing reviews with human confirmation")
                .description("""
                        An agent reads orders, temperature windows, reconciliation results and policies through read-only tools
                        and proposes a decision. Nothing changes until a funder confirms the proposal.
                        
                        All endpoints need the FUNDER role, except the audit reports, which need OPERATOR. Every run is stored, and its summary hash is anchored on chain.""")
                .verify();
    }
}
