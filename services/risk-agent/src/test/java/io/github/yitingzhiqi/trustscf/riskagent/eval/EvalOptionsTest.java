package io.github.yitingzhiqi.trustscf.riskagent.eval;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.yitingzhiqi.trustscf.common.ai.ModelProvider;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;

class EvalOptionsTest {

    private static final Path ROOT = Path.of("repo");

    @Test
    void defaultRunsQwenOnceWithoutJudge() {
        EvalOptions options = EvalOptions.parse("", ROOT);
        assertThat(options.models()).containsExactly(ModelProvider.QWEN);
        assertThat(options.tasks()).isEmpty();
        assertThat(options.repeat()).isEqualTo(1);
        assertThat(options.concurrency()).isEqualTo(2);
        assertThat(options.judgeFor(ModelProvider.QWEN)).isNull();
        assertThat(options.out()).isEqualTo(ROOT.resolve("target/agent-eval"));
    }

    @Test
    void samplingComesFromTheServiceConfigurationUnlessOverridden() throws Exception {
        var configured = EvalEnvironment.agentProperties(EvalOptions.parse("", ROOT).agentOverrides());
        assertThat(configured.temperature()).isZero();
        assertThat(configured.seed()).isEqualTo(20261222);
        var overridden = EvalEnvironment.agentProperties(
                EvalOptions.parse("--temperature default --seed 7", ROOT).agentOverrides());
        assertThat(overridden.temperature()).isNull();
        assertThat(overridden.seed()).isEqualTo(7);
        assertThatThrownBy(() -> EvalEnvironment.agentProperties(
                EvalOptions.parse("--temperature 1.5", ROOT).agentOverrides()))
                .hasStackTraceContaining("trustscf.risk-agent.temperature must be within [0, 1]");
        assertThatThrownBy(() -> EvalEnvironment.agentProperties(
                Map.of("TRUSTSCF_RISK_AGENT_SEED", "-1")))
                .hasStackTraceContaining("trustscf.risk-agent.seed must not be negative");
    }

    @Test
    void rejectsJudgeFromTheSameVendorWithoutDifferentAlternate() {
        assertThatThrownBy(() -> EvalOptions.parse("--models qwen,openai --judge openai", ROOT))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("--alt-judge");
        assertThatThrownBy(() -> EvalOptions.parse("--models openai --judge openai --alt-judge openai", ROOT))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("--alt-judge");
    }

    @Test
    void usesAlternateOnlyForCandidatesFromThePrimaryJudgeVendor() {
        EvalOptions options = EvalOptions.parse(
                "--models qwen,deepseek,openai --judge openai --alt-judge qwen --out 'target/eval report'", ROOT);
        assertThat(options.judgeFor(ModelProvider.OPENAI)).isEqualTo(ModelProvider.QWEN);
        assertThat(options.judgeFor(ModelProvider.QWEN)).isEqualTo(ModelProvider.OPENAI);
        assertThat(options.judgeFor(ModelProvider.DEEPSEEK)).isEqualTo(ModelProvider.OPENAI);
        assertThat(options.out()).isEqualTo(ROOT.resolve("target/eval report"));
    }

    @Test
    void missingKeyErrorContainsOnlyTheVariableName() {
        EvalOptions options = EvalOptions.parse("--models qwen --judge deepseek", ROOT);
        assertThatThrownBy(() -> options.requiredKeys(Map.of("TRUSTSCF_DASHSCOPE_API_KEY", "example-key")::get))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("TRUSTSCF_DEEPSEEK_API_KEY");
        assertThatThrownBy(() -> options.requiredKeys(name -> " "))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("TRUSTSCF_DASHSCOPE_API_KEY");
    }
}
