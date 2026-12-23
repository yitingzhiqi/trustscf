package io.github.yitingzhiqi.trustscf.knowledge;

import io.github.yitingzhiqi.trustscf.common.apidoc.ApiDocs;
import io.github.yitingzhiqi.trustscf.knowledge.web.Operator;
import org.junit.jupiter.api.Test;

/** docs/api/knowledge.json matches the controllers (T613, ADR-0037); `make api-docs` rewrites it. */
class OpenApiDocsTest {

    @Test
    void committedDocumentMatchesControllers() {
        ApiDocs.forService("knowledge", KnowledgeApplication.class)
                .title("Knowledge: documents, search and grounded answers")
                .description("""
                        Imports contracts and policies, anchors their hash on chain, and answers questions with citations
                        (BM25 plus vector search, fusion, rerank).
                        
                        A document whose original no longer matches the chain is not used in answers. When the documents do not
                        hold the answer, the service refuses instead of guessing.
                        
                        An OPERATOR rebuilds and switches the search index under `/api/knowledge/ops/index`.""")
                .resolvedArgument(Operator.class)
                .verify();
    }
}
