package io.github.yitingzhiqi.trustscf.rageval;

import io.github.yitingzhiqi.trustscf.common.ai.ChatRequest;
import io.github.yitingzhiqi.trustscf.common.ai.ChatResult;
import io.github.yitingzhiqi.trustscf.common.ai.EmbeddingRequest;
import io.github.yitingzhiqi.trustscf.common.ai.EmbeddingResult;
import io.github.yitingzhiqi.trustscf.common.ai.ModelClient;
import io.github.yitingzhiqi.trustscf.common.ai.ModelProvider;
import io.github.yitingzhiqi.trustscf.common.ai.RerankRequest;
import io.github.yitingzhiqi.trustscf.common.ai.RerankResult;
import io.github.yitingzhiqi.trustscf.common.ai.TokenUsage;
import io.github.yitingzhiqi.trustscf.common.ai.ToolChatRequest;
import io.github.yitingzhiqi.trustscf.common.ai.ToolChatResult;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.Function;

/** Scripted judge model: replies are computed from the request; every request is recorded. */
final class FakeModelClient implements ModelClient {

    final List<ChatRequest> requests = Collections.synchronizedList(new ArrayList<>());
    private final Function<ChatRequest, Object> reply;

    /** @param reply returns the reply text, or a RuntimeException to throw */
    FakeModelClient(Function<ChatRequest, Object> reply) {
        this.reply = reply;
    }

    @Override
    public ChatResult chat(ChatRequest request) {
        requests.add(request);
        Object r = reply.apply(request);
        if (r instanceof RuntimeException e) {
            throw e;
        }
        return new ChatResult((String) r, ModelProvider.OPENAI, "gpt-test", "stop", new TokenUsage(100, 20),
                Duration.ofMillis(5));
    }

    @Override
    public EmbeddingResult embed(EmbeddingRequest request) {
        throw new UnsupportedOperationException();
    }

    @Override
    public RerankResult rerank(RerankRequest request) {
        throw new UnsupportedOperationException();
    }

    @Override
    public ToolChatResult chatWithTools(ToolChatRequest request) {
        throw new UnsupportedOperationException();
    }
}
