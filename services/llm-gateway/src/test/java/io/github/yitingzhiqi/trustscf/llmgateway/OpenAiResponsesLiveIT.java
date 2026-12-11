package io.github.yitingzhiqi.trustscf.llmgateway;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.yitingzhiqi.trustscf.common.ai.AgentTools;
import io.github.yitingzhiqi.trustscf.common.ai.ChatRequest;
import io.github.yitingzhiqi.trustscf.common.ai.ModelClientProperties;
import io.github.yitingzhiqi.trustscf.common.ai.ModelClients;
import io.github.yitingzhiqi.trustscf.common.ai.ModelProvider;
import io.github.yitingzhiqi.trustscf.common.ai.ToolChatRequest;
import io.github.yitingzhiqi.trustscf.common.ai.ToolChatResult;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

@EnabledIfSystemProperty(named = "trustscf.ai.live", matches = "true")
@EnabledIfEnvironmentVariable(named = "TRUSTSCF_OPENAI_API_KEY", matches = ".*\\S.*")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
    "trustscf.llm-gateway.rate-limit.enabled=false",
    "trustscf.llm-gateway.openai.chat-api=responses"
})
class OpenAiResponsesLiveIT {

    @LocalServerPort
    int port;

    @Test
    void completesTwoTurnsWithAFunctionToolAndReasoning() {
        var properties = new ModelClientProperties();
        properties.setTimeout(Duration.ofSeconds(90));
        properties.setMaxRetries(0);
        properties.getOpenai().setChatModel("gpt-5.5");
        properties.getOpenai().setReasoningEffort("medium");
        properties.getGateway().setEnabled(true);
        properties.getGateway().setBaseUrl("http://127.0.0.1:" + port);
        properties.getGateway().setCallerId("t407-live");

        var client = ModelClients.create(properties, null, null);
        var request = ChatRequest.of("Call the fixture tool once, then reply with the code it returns.")
                .withProvider(ModelProvider.OPENAI).withMaxTokens(1024);
        var result = client.chatWithTools(new ToolChatRequest(request, AgentTools.fromAnnotated(new Fixture()), 2));

        assertThat(result.provider()).isEqualTo(ModelProvider.OPENAI);
        assertThat(result.outcome()).isEqualTo(ToolChatResult.Outcome.ANSWERED);
        assertThat(result.modelTurns()).isEqualTo(2);
        assertThat(result.steps()).singleElement().satisfies(step -> {
            assertThat(step.tool()).isEqualTo("fixture");
            assertThat(step.failed()).isFalse();
        });
        assertThat(result.text()).contains("4872");
        assertThat(result.usage().totalTokens()).isPositive();
    }

    static class Fixture {

        @Tool(description = "Return the fixture code")
        public String fixture() {
            return "4872";
        }
    }
}
