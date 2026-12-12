package io.github.yitingzhiqi.trustscf.p4demo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class P4ConfigTest {

    private final Map<String, String> env = new HashMap<>(Map.of(
            "TRUSTSCF_AI_GATEWAY_ENABLED", "true",
            "TRUSTSCF_AI_GATEWAY_URL", "http://127.0.0.1:38408",
            "TRUSTSCF_AI_GATEWAY_CALLER_ID", "demo-modelclient",
            "TRUSTSCF_DASHSCOPE_API_KEY", "test-only"));

    @Test
    void usesGatewayAndEnablesOpenAiOnlyForNonBlankKey() {
        String[] args = {"work"};
        var config = P4Config.parse(args, env);
        assertThat(config.gateway().getPort()).isEqualTo(38408);
        assertThat(config.work()).isEqualTo(Path.of("work"));
        assertThat(config.openAi()).isFalse();
        env.put("TRUSTSCF_OPENAI_API_KEY", " ");
        assertThat(P4Config.parse(args, env).openAi()).isFalse();
        env.put("TRUSTSCF_OPENAI_API_KEY", "test-only");
        assertThat(P4Config.parse(args, env).openAi()).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"http://remote.invalid:38408", "http://127.0.0.1:38408/v1", "http://127.0.0.1", "bad url"})
    void rejectsInvalidGatewayRoots(String url) {
        env.put("TRUSTSCF_AI_GATEWAY_URL", url);
        assertThatThrownBy(() -> P4Config.parse(new String[]{"work"}, env))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("gateway root URL");
    }

    @Test
    void requiresWorkDirectoryAndDashScopeKey() {
        assertThatThrownBy(() -> P4Config.parse(new String[0], env)).hasMessageContaining("work directory");
        env.remove("TRUSTSCF_DASHSCOPE_API_KEY");
        assertThatThrownBy(() -> P4Config.parse(new String[]{"work"}, env)).hasMessageContaining("DASHSCOPE");
    }
}
