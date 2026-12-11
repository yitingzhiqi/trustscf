package io.github.yitingzhiqi.trustscf.llmgateway;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.yitingzhiqi.trustscf.common.ai.ChatRequest;
import io.github.yitingzhiqi.trustscf.common.ai.EmbeddingRequest;
import io.github.yitingzhiqi.trustscf.common.ai.ModelClientProperties;
import io.github.yitingzhiqi.trustscf.common.ai.ModelClients;
import io.github.yitingzhiqi.trustscf.common.ai.RerankRequest;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

@EnabledIfSystemProperty(named = "trustscf.ai.live", matches = "true")
@EnabledIfEnvironmentVariable(named = "TRUSTSCF_DASHSCOPE_API_KEY", matches = ".*\\S.*")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class LlmGatewayLiveIT {

    @LocalServerPort
    int port;

    @Test
    void measuresQwenThroughGatewayAndDirectly() {
        var directProperties = new ModelClientProperties();
        directProperties.setMaxRetries(0);
        var direct = ModelClients.create(directProperties, System.getenv("TRUSTSCF_DASHSCOPE_API_KEY"), null);
        var gatewayProperties = new ModelClientProperties();
        gatewayProperties.setMaxRetries(0);
        gatewayProperties.getGateway().setEnabled(true);
        gatewayProperties.getGateway().setBaseUrl("http://127.0.0.1:" + port);
        gatewayProperties.getGateway().setCallerId("t401-live");
        var gateway = ModelClients.create(gatewayProperties, null, null);

        var chatRequest = ChatRequest.of("Reply with the digit only.", "1+1=?").withMaxTokens(16).withTemperature(0.0);
        var gatewayChat = gateway.chat(chatRequest);
        var directChat = direct.chat(chatRequest);
        assertThat(gatewayChat.text()).contains("2");
        assertThat(directChat.text()).contains("2");
        report("chat", gatewayChat.latency(), directChat.latency());

        var embedRequest = new EmbeddingRequest(List.of("synthetic cold-chain delivery"), 64);
        var gatewayEmbed = gateway.embed(embedRequest);
        var directEmbed = direct.embed(embedRequest);
        assertThat(gatewayEmbed.vectors()).singleElement().satisfies(vector -> assertThat(vector).hasSize(64));
        assertThat(directEmbed.vectors()).singleElement().satisfies(vector -> assertThat(vector).hasSize(64));
        report("embedding", gatewayEmbed.latency(), directEmbed.latency());

        var rerankRequest = RerankRequest.of("payment due date",
                List.of("The invoice is due in 30 days.", "A shipment of apples arrived."));
        var gatewayRerank = gateway.rerank(rerankRequest);
        var directRerank = direct.rerank(rerankRequest);
        assertThat(gatewayRerank.results()).hasSize(2);
        assertThat(directRerank.results()).hasSize(2);
        report("rerank", gatewayRerank.latency(), directRerank.latency());
    }

    private static void report(String operation, Duration gateway, Duration direct) {
        System.out.printf("[T401 live] qwen %s gateway=%dms direct=%dms%n",
                operation, gateway.toMillis(), direct.toMillis());
    }
}
