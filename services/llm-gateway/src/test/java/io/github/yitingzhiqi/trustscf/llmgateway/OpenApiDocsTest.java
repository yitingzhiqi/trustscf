package io.github.yitingzhiqi.trustscf.llmgateway;

import io.github.yitingzhiqi.trustscf.common.apidoc.ApiDocs;
import io.github.yitingzhiqi.trustscf.common.apidoc.ApiStyle;
import org.junit.jupiter.api.Test;

/** docs/api/llm-gateway.json matches the controllers (T613, ADR-0037); `make api-docs` rewrites it. */
class OpenApiDocsTest {

    @Test
    void committedDocumentMatchesControllers() {
        ApiDocs.forService("llm-gateway", LlmGatewayApplication.class)
                .title("LLM Gateway: one entry to all model vendors")
                .description("""
                        OpenAI-compatible endpoints in front of Qwen, DeepSeek and OpenAI, with fallback, circuit breaking,
                        per-caller limits, exact-match cache, redaction of personal data and billing.
                        
                        `/v1` is internal: other services call it, browsers and gateway-edge do not. Only the operator
                        reports under `/api/llm-gateway/ops` go through gateway-edge. Streaming is not supported.
                        A vendor error that ends the request keeps the vendor's status and body.""")
                .style(ApiStyle.LLM_GATEWAY)
                .verify();
    }
}
