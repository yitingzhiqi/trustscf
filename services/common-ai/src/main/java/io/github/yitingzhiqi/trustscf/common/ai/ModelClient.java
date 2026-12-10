package io.github.yitingzhiqi.trustscf.common.ai;

/**
 * The only way business code calls a model (AGENTS.md section 7, ADR-0014). Implementations hide
 * which vendor and which wire protocol is used; in P4 the implementation switches to llm-gateway
 * without changing callers.
 *
 * <p>Both methods are blocking and thread-safe. Failures surface as {@link ModelClientException}
 * with a {@link ModelClientException.Kind} the caller can act on (retry later, fail fast, fix the
 * request). Prompts and answers are never logged by this module.
 */
public interface ModelClient {

    ChatResult chat(ChatRequest request);

    EmbeddingResult embed(EmbeddingRequest request);
}
