package io.github.yitingzhiqi.trustscf.llmgateway;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import java.util.List;
import java.util.Map;

/**
 * The parts of the OpenAI format worth documenting (T613). Named by the OpenAPI annotations only: the gateway
 * itself passes JSON through and never binds a body to these types.
 */
final class OpenAiShapes {

    private static final String MODEL = "`<provider>/<model>`";

    private OpenAiShapes() {
    }

    @Schema(name = "ChatRequest")
    record Chat(
            @NotNull @Schema(description = MODEL, example = "qwen/qwen-plus") String model,
            @NotEmpty List<Message> messages,
            @Schema(description = "0 makes the answer eligible for the cache") Double temperature,
            Integer max_tokens,
            @Schema(description = "OpenAI function tools") List<Map<String, Object>> tools,
            @Schema(description = "true sends the answer as server-sent events") Boolean stream) {
    }

    @Schema(name = "ChatMessage")
    record Message(
            @NotNull @Schema(allowableValues = {"system", "user", "assistant", "tool"}) String role,
            String content) {
    }

    @Schema(name = "ChatCompletion")
    record Completion(String id, String model, List<Choice> choices, Usage usage) {
    }

    @Schema(name = "ChatChoice")
    record Choice(int index, Message message, String finish_reason) {
    }

    @Schema(name = "TokenUsage")
    record Usage(long prompt_tokens, long completion_tokens, long total_tokens) {
    }

    @Schema(name = "EmbeddingsRequest")
    record Embeddings(
            @NotNull @Schema(description = MODEL, example = "qwen/text-embedding-v4") String model,
            @NotEmpty List<String> input,
            Integer dimensions) {
    }

    @Schema(name = "EmbeddingsResponse")
    record EmbeddingsReply(String model, List<Vector> data, Usage usage) {
    }

    @Schema(name = "EmbeddingVector")
    record Vector(int index, List<Double> embedding) {
    }

    @Schema(name = "RerankRequest")
    record Rerank(
            @NotNull @Schema(description = MODEL, example = "qwen/qwen3-rerank") String model,
            @NotNull String query,
            @NotEmpty List<String> documents,
            Integer top_n) {
    }

    @Schema(name = "RerankResponse")
    record RerankReply(String model, List<Ranked> results, Usage usage) {
    }

    @Schema(name = "RankedDocument")
    record Ranked(int index, double relevance_score) {
    }
}
