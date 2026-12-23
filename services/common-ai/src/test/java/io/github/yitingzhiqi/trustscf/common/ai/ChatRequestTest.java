package io.github.yitingzhiqi.trustscf.common.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class ChatRequestTest {

    @Test
    void rejectsMalformedConversations() {
        assertThatThrownBy(() -> new ChatRequest(null, null, List.of(), null, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ChatRequest(null, null, List.of(ChatMessage.assistant("a")), null, null))
                .hasMessageContaining("first");
        assertThatThrownBy(() -> new ChatRequest(null, null,
                List.of(ChatMessage.user("a"), ChatMessage.user("b")), null, null)).hasMessageContaining("alternate");
        assertThatThrownBy(() -> new ChatRequest(null, null,
                List.of(ChatMessage.user("a"), ChatMessage.assistant("b")), null, null)).hasMessageContaining("last");
        assertThatThrownBy(() -> ChatMessage.user(" ")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsOutOfRangeSettings() {
        assertThatThrownBy(() -> ChatRequest.of("q").withMaxTokens(0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ChatRequest.of("q").withTemperature(1.5)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ChatRequest.of("q").withTemperature(-0.1)).isInstanceOf(IllegalArgumentException.class);
        assertThat(ChatRequest.of("q").withTemperature(0.0).temperature()).isZero();
        assertThatThrownBy(() -> ChatRequest.of("q").withSeed(-1)).isInstanceOf(IllegalArgumentException.class);
        assertThat(ChatRequest.of("q").withSeed(7).withMaxTokens(9).withTemperature(0.0)
                .withProvider(ModelProvider.QWEN).seed()).isEqualTo(7);
    }

    @Test
    void blankSystemPromptIsDropped() {
        assertThat(ChatRequest.of("  ", "q").system()).isNull();
    }

    @Test
    void messagesAreCopied() {
        List<ChatMessage> source = new ArrayList<>(List.of(ChatMessage.user("q")));
        ChatRequest request = new ChatRequest(null, null, source, null, null);
        source.add(ChatMessage.assistant("later"));
        assertThat(request.messages()).hasSize(1);
    }

    @Test
    void embeddingRequestValidatesInput() {
        assertThatThrownBy(() -> EmbeddingRequest.of(List.of())).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> EmbeddingRequest.of(List.of("a", " "))).hasMessageContaining("text 1");
        assertThatThrownBy(() -> new EmbeddingRequest(List.of("a"), 100)).hasMessageContaining("unsupported");
        assertThat(new EmbeddingRequest(List.of("a"), 2048).dimensions()).isEqualTo(2048);
    }

    @Test
    void embeddingModelNamesCarryTheProvider() {
        var id = EmbeddingModelId.parse("OpenAI/text-embedding-3-large");
        assertThat(id).isEqualTo(new EmbeddingModelId(ModelProvider.OPENAI, "text-embedding-3-large"));
        assertThat(EmbeddingModelId.parse(id.toString())).isEqualTo(id).hasToString("openai/text-embedding-3-large");
        for (String bad : new String[] {null, "", "text-embedding-v4", "/x", "qwen/", "acme/x", "qwen/a b"}) {
            assertThatThrownBy(() -> EmbeddingModelId.parse(bad)).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void finishReasonsAreNormalised() {
        assertThat(ChatBackend.normaliseFinishReason("end_turn")).isEqualTo("stop");
        assertThat(ChatBackend.normaliseFinishReason("STOP")).isEqualTo("stop");
        assertThat(ChatBackend.normaliseFinishReason("max_tokens")).isEqualTo("length");
        assertThat(ChatBackend.normaliseFinishReason("length")).isEqualTo("length");
        assertThat(ChatBackend.normaliseFinishReason("refusal")).isEqualTo("refusal");
        assertThat(ChatBackend.normaliseFinishReason(null)).isEqualTo("unknown");
    }
}
