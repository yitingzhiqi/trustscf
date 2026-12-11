package io.github.yitingzhiqi.trustscf.common.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.yitingzhiqi.trustscf.common.ai.FakeProvider.Reply;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;

class ModelClientGatewayTest {

    private static final String CHAT = "/v1/chat/completions";
    private static final Reply ANSWER = Reply.ok(FakeProvider.openAiChat("ok", "stop", 2, 1));

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withInitializer(ctx -> ctx.getEnvironment().getPropertySources()
                    .remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME))
            .withConfiguration(AutoConfigurations.of(ModelClientAutoConfiguration.class))
            .withPropertyValues("trustscf.ai.max-retries=0");

    @Test
    void sendsEverySupportedOperationToGatewayWithoutProviderKeys() {
        try (FakeProvider gateway = new FakeProvider()) {
            gateway.then(ANSWER).then(ANSWER).then(ANSWER)
                    .then(Reply.ok(FakeProvider.openAiToolCalls(2, 1,
                            new String[] {"getReceivable", "{\"id\":42}"})))
                    .then(ANSWER)
                    .then(FakeProvider.openAiEmbeddings(1, 64))
                    .then(Reply.ok("{\"results\":[{\"index\":0,\"relevance_score\":0.8}]}"));
            runner.withPropertyValues("trustscf.ai.gateway.enabled=true",
                    "trustscf.ai.gateway.base-url=" + gateway.url("/"), "spring.application.name=knowledge")
                    .run(ctx -> {
                        ModelClient client = ctx.getBean(ModelClient.class);
                        for (ModelProvider provider : List.of(ModelProvider.QWEN, ModelProvider.DEEPSEEK,
                                ModelProvider.OPENAI)) {
                            assertThat(client.chat(ChatRequest.of("fixture").withProvider(provider)
                                    .withMaxTokens(42)).text()).isEqualTo("ok");
                        }
                        ToolChatResult tools = client.chatWithTools(new ToolChatRequest(ChatRequest.of("fixture"),
                                AgentTools.fromAnnotated(new ToolCallingTest.ReceivableTools()), 2));
                        assertThat(tools.modelTurns()).isEqualTo(2);
                        assertThat(tools.steps()).hasSize(1);
                        assertThat(client.embed(new EmbeddingRequest(List.of("fixture"), 64)).vectors()).hasSize(1);
                        var rerank = client.rerank(RerankRequest.of("fixture", List.of("document")));
                        assertThat(rerank.results()).hasSize(1);
                        assertThat(rerank.model()).isEqualTo("qwen3-rerank");
                        assertThatThrownBy(() -> client.chat(ChatRequest.of("fixture").withProvider(ModelProvider.CLAUDE)))
                                .isInstanceOfSatisfying(ModelClientException.class,
                                        error -> assertThat(error.kind()).isEqualTo(ModelClientException.Kind.NOT_CONFIGURED));
                    });

            var requests = gateway.requests();
            assertThat(requests).hasSize(7).allSatisfy(req -> {
                assertThat(req.header("X-Caller-Id")).isEqualTo("knowledge");
                assertThat(req.header("Authorization")).isEqualTo("Bearer gateway-placeholder");
            });
            assertThat(requests.stream().map(FakeProvider.Recorded::path))
                    .containsExactly(CHAT, CHAT, CHAT, CHAT, CHAT, "/v1/embeddings", "/v1/reranks");
            assertThat(requests.stream().map(r -> r.body().path("model").asString()))
                    .containsExactly("qwen/qwen-plus", "deepseek/deepseek-flash", "openai/gpt-5.5", "qwen/qwen-plus",
                            "qwen/qwen-plus", "qwen/text-embedding-v4", "qwen/qwen3-rerank");
            assertThat(requests.get(0).body().path("enable_thinking").asBoolean(true)).isFalse();
            assertThat(requests.get(1).body().path("thinking").path("type").asString()).isEqualTo("disabled");
            assertThat(requests.get(2).body().path("max_completion_tokens").asInt()).isEqualTo(42);
            assertThat(requests.get(2).body().path("reasoning_effort").asString()).isEqualTo("medium");
            assertThat(requests.get(3).body().path("tools")).isNotEmpty();
            assertThat(requests.get(4).body().path("messages").findValuesAsString("role")).contains("tool");
            assertThat(requests.get(5).body().path("encoding_format").asString()).isEqualTo("float");
        }
    }

    @Test
    void bindsTheThreeEnvironmentVariablesAndUsesExplicitCallerId() {
        try (FakeProvider gateway = new FakeProvider()) {
            gateway.then(ANSWER);
            runner.withInitializer(ctx -> ctx.getEnvironment().getPropertySources().addFirst(
                    new SystemEnvironmentPropertySource("gateway-test-systemEnvironment", Map.of(
                            "TRUSTSCF_AI_GATEWAY_ENABLED", "true",
                            "TRUSTSCF_AI_GATEWAY_URL", gateway.url(""),
                            "TRUSTSCF_AI_GATEWAY_CALLER_ID", "agent:fixture"))))
                    .withPropertyValues("spring.application.name=unused")
                    .run(ctx -> assertThat(ctx.getBean(ModelClient.class).chat(ChatRequest.of("fixture")).text())
                            .isEqualTo("ok"));
            assertThat(gateway.requests().getFirst().header("X-Caller-Id")).isEqualTo("agent:fixture");
        }
    }
}
