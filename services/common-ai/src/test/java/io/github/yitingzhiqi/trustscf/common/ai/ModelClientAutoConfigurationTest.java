package io.github.yitingzhiqi.trustscf.common.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.yitingzhiqi.trustscf.common.ai.FakeProvider.Reply;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.StandardEnvironment;

class ModelClientAutoConfigurationTest {

    /**
     * The real process environment is removed so a developer's or CI's actual
     * TRUSTSCF_*_API_KEY cannot change the outcome; the tests set those names as properties instead.
     */
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withInitializer(ctx -> ctx.getEnvironment().getPropertySources()
                    .remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME))
            .withConfiguration(AutoConfigurations.of(ModelClientAutoConfiguration.class));

    @Test
    void startsWithoutKeysAndFailsCallsClearly() {
        runner.run(ctx -> {
            assertThat(ctx).hasSingleBean(ModelClient.class);
            DefaultModelClient client = (DefaultModelClient) ctx.getBean(ModelClient.class);
            assertThat(client.configuredChatProviders()).isEmpty();
            assertThatThrownBy(() -> client.chat(ChatRequest.of("hi")))
                    .isInstanceOfSatisfying(ModelClientException.class,
                            e -> assertThat(e.kind()).isEqualTo(ModelClientException.Kind.NOT_CONFIGURED));
        });
    }

    @Test
    void readsKeysFromTheDedicatedEnvironmentVariables() {
        try (FakeProvider claude = new FakeProvider()) {
            claude.then(Reply.ok(FakeProvider.anthropicMessage("ok", "end_turn", 1, 1)));
            runner.withPropertyValues(
                            "TRUSTSCF_ANTHROPIC_API_KEY=from-env",
                            "trustscf.ai.default-chat-provider=claude",
                            "trustscf.ai.max-retries=0",
                            "trustscf.ai.claude.base-url=" + claude.url(""))
                    .run(ctx -> {
                        DefaultModelClient client = (DefaultModelClient) ctx.getBean(ModelClient.class);
                        assertThat(client.configuredChatProviders()).containsExactly(ModelProvider.CLAUDE);
                        assertThat(client.chat(ChatRequest.of("hi")).text()).isEqualTo("ok");
                    });
            assertThat(claude.requests().getFirst().header("x-api-key")).isEqualTo("from-env");
        }
    }

    @Test
    void readsTheOpenAiKeyFromItsOwnVariable() {
        try (FakeProvider openai = new FakeProvider()) {
            openai.then(Reply.ok(FakeProvider.openAiChat("ok", "stop", 1, 1)));
            runner.withPropertyValues(
                            "TRUSTSCF_OPENAI_API_KEY=openai-from-env",
                            "trustscf.ai.max-retries=0",
                            "trustscf.ai.openai.base-url=" + openai.url("/v1"))
                    .run(ctx -> {
                        DefaultModelClient client = (DefaultModelClient) ctx.getBean(ModelClient.class);
                        assertThat(client.configuredChatProviders()).containsExactly(ModelProvider.OPENAI);
                        assertThat(client.chat(ChatRequest.of("hi").withProvider(ModelProvider.OPENAI)).text())
                                .isEqualTo("ok");
                    });
            assertThat(openai.requests().getFirst().header("Authorization")).isEqualTo("Bearer openai-from-env");
        }
    }

    @Test
    void deepSeekIsNotWiredWithoutItsKey() {
        runner.run(ctx -> {
            DefaultModelClient client = (DefaultModelClient) ctx.getBean(ModelClient.class);
            assertThat(client.configuredChatProviders()).doesNotContain(ModelProvider.DEEPSEEK);
            assertThatThrownBy(() -> client.chat(ChatRequest.of("hi").withProvider(ModelProvider.DEEPSEEK)))
                    .isInstanceOfSatisfying(ModelClientException.class,
                            e -> assertThat(e.kind()).isEqualTo(ModelClientException.Kind.NOT_CONFIGURED));
        });
    }

    @Test
    void bindsDeepSeekSettingsAndDisablesThinkingOnEveryRequest() {
        try (FakeProvider deepseek = new FakeProvider()) {
            deepseek.then(Reply.ok(FakeProvider.openAiChat("ok", "stop", 1, 1)))
                    .then(Reply.ok(FakeProvider.openAiToolCalls(1, 1,
                            new String[] {"getReceivable", "{\"id\":42}"})))
                    .then(Reply.ok(FakeProvider.openAiChat("confirmed", "stop", 1, 1)));
            runner.withPropertyValues(
                            "TRUSTSCF_DEEPSEEK_API_KEY=deepseek-from-env",
                            "trustscf.ai.max-retries=0",
                            "trustscf.ai.deepseek.base-url=" + deepseek.url(""),
                            "trustscf.ai.deepseek.chat-model=deepseek-test")
                    .run(ctx -> {
                        ModelClientProperties.DeepSeek settings =
                                ctx.getBean(ModelClientProperties.class).getDeepseek();
                        assertThat(settings.getBaseUrl()).isEqualTo(deepseek.url(""));
                        assertThat(settings.getChatModel()).isEqualTo("deepseek-test");
                        ModelClient client = ctx.getBean(ModelClient.class);
                        ChatRequest request = ChatRequest.of("hi").withProvider(ModelProvider.DEEPSEEK)
                                .withMaxTokens(48).withTemperature(0.2).withSeed(7);
                        assertThat(client.chat(request).text()).isEqualTo("ok");
                        ToolChatResult result = client.chatWithTools(new ToolChatRequest(request,
                                AgentTools.fromAnnotated(new ToolCallingTest.ReceivableTools()), 3));
                        assertThat(result.steps()).hasSize(1);
                        assertThat(result.text()).isEqualTo("confirmed");
                    });
            assertThat(deepseek.requests()).hasSize(3).allSatisfy(req -> {
                assertThat(req.path()).isEqualTo("/chat/completions");
                assertThat(req.header("Authorization")).isEqualTo("Bearer deepseek-from-env");
                assertThat(req.body().get("temperature").asDouble()).isEqualTo(0.2);
                assertThat(req.body().has("seed")).isFalse();
                assertThat(req.body().at("/thinking/type").asString()).isEqualTo("disabled");
                assertThat(req.body().get("model").asString()).isEqualTo("deepseek-test");
                assertThat(req.body().get("max_tokens").asInt()).isEqualTo(48);
                assertThat(req.body().get("temperature").asDouble()).isEqualTo(0.2);
            });
        }
    }

    @Test
    void explicitPropertyWinsOverEnvironmentVariable() {
        try (FakeProvider qwen = new FakeProvider()) {
            qwen.then(Reply.ok(FakeProvider.openAiChat("ok", "stop", 1, 1)));
            runner.withPropertyValues(
                            "TRUSTSCF_DASHSCOPE_API_KEY=from-env",
                            "trustscf.ai.qwen.api-key=from-property",
                            "trustscf.ai.max-retries=0",
                            "trustscf.ai.qwen.base-url=" + qwen.url("/v1"))
                    .run(ctx -> ctx.getBean(ModelClient.class).chat(ChatRequest.of("hi")));
            assertThat(qwen.requests().getFirst().header("Authorization")).isEqualTo("Bearer from-property");
        }
    }

    @Test
    void realProcessEnvironmentIsIgnoredByTheseTests() {
        runner.run(ctx -> assertThat(ctx.getEnvironment().getPropertySources()
                .contains(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME)).isFalse());
    }

    @Test
    void backsOffWhenTheServiceDefinesItsOwnClient() {
        ModelClient custom = new ModelClient() {
            @Override
            public ChatResult chat(ChatRequest request) {
                throw new UnsupportedOperationException();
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
        };
        runner.withBean(ModelClient.class, () -> custom)
                .run(ctx -> assertThat(ctx.getBean(ModelClient.class)).isSameAs(custom));
    }
}
