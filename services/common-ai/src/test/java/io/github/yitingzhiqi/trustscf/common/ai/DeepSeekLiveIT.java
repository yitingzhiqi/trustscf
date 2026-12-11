package io.github.yitingzhiqi.trustscf.common.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import org.junit.jupiter.api.Test;

class DeepSeekLiveIT {

    @Test
    void completesAToolCallAndAnswers() {
        assumeTrue(Boolean.getBoolean("trustscf.ai.live"), "live model calls are off");
        String key = System.getenv(ModelClientAutoConfiguration.DEEPSEEK_KEY_ENV);
        assumeTrue(ModelClients.hasText(key), "no " + ModelClientAutoConfiguration.DEEPSEEK_KEY_ENV);
        ModelClient client = ModelClients.create(new ModelClientProperties(), null, null, null, key);
        ChatRequest chat = ChatRequest.of("Call getReceivable for id 42, then answer with its status.",
                "What is the status of receivable 42?").withProvider(ModelProvider.DEEPSEEK);
        ToolChatResult result = client.chatWithTools(new ToolChatRequest(chat,
                AgentTools.fromAnnotated(new ToolCallingTest.ReceivableTools()).only("getReceivable"), 4));

        assertThat(result.outcome()).isEqualTo(ToolChatResult.Outcome.ANSWERED);
        assertThat(result.steps()).anySatisfy(step -> {
            assertThat(step.tool()).isEqualTo("getReceivable");
            assertThat(step.failed()).isFalse();
        });
        assertThat(result.text()).containsIgnoringCase("confirmed");
    }
}
