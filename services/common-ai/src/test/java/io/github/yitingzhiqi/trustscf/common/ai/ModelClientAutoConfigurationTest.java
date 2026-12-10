package io.github.yitingzhiqi.trustscf.common.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.yitingzhiqi.trustscf.common.ai.FakeProvider.Reply;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

class ModelClientAutoConfigurationTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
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
        };
        runner.withBean(ModelClient.class, () -> custom)
                .run(ctx -> assertThat(ctx.getBean(ModelClient.class)).isSameAs(custom));
    }
}
