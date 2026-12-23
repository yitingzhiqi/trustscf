package io.github.yitingzhiqi.trustscf.common.ai;

import java.util.function.Consumer;

/**
 * The only way business code calls a model (AGENTS.md section 7, ADR-0014). Implementations hide
 * which vendor and which wire protocol is used; in P4 the implementation switches to llm-gateway
 * without changing callers.
 *
 * <p>All methods are blocking and thread-safe. Failures surface as {@link ModelClientException}
 * with a {@link ModelClientException.Kind} the caller can act on (retry later, fail fast, fix the
 * request). Prompts and answers are never logged by this module.
 */
public interface ModelClient {

    ChatResult chat(ChatRequest request);

    /**
     * As {@link #chat}, but also hands the answer over in pieces while the model writes it (ADR-0046). The pieces
     * add up to {@link ChatResult#text()}. {@code onText} runs on the calling thread; an exception it throws ends
     * the call and reaches the caller unchanged. When this method throws, the pieces so far are not an answer.
     *
     * <p>An implementation that cannot stream hands over the whole text at once.
     */
    default ChatResult chatStream(ChatRequest request, Consumer<String> onText) {
        ChatResult result = chat(request);
        onText.accept(result.text());
        return result;
    }

    /** Vectors from the model the request names, never from another one: see {@link EmbeddingRequest}. */
    EmbeddingResult embed(EmbeddingRequest request);

    /**
     * Lets the model call tools before it answers (ADR-0008). Each tool call is logged by common-ai (name,
     * latency, outcome, hashes of arguments and result) and returned in {@link ToolChatResult#steps()}.
     * A tool that throws does not end the run: the model sees an error text instead.
     */
    ToolChatResult chatWithTools(ToolChatRequest request);

    /**
     * Orders candidate texts by relevance to a query (Qwen {@code qwen3-rerank}, ADR-0007). Behind llm-gateway a chat
     * model may stand in when Qwen is down; {@link RerankResult#provider()} says who scored (ADR-0047).
     */
    RerankResult rerank(RerankRequest request);
}
