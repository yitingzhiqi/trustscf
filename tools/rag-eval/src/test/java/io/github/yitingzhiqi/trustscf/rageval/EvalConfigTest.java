package io.github.yitingzhiqi.trustscf.rageval;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.yitingzhiqi.trustscf.common.ai.ModelProvider;
import java.net.URI;
import org.junit.jupiter.api.Test;

class EvalConfigTest {

    @Test
    void defaultsScoreByRulesOnly() {
        EvalConfig c = EvalConfig.parse(new String[0]);

        assertThat(c.judge()).isNull();
        assertThat(c.knowledgeUrl()).isEqualTo(URI.create("http://localhost:8083"));
        assertThat(c.topK()).isEqualTo(20);
        assertThat(c.questionsOnly()).isFalse();
    }

    @Test
    void parsesJudgeOptions() {
        EvalConfig c = EvalConfig.parse(new String[] {"--judge", "openai", "--judge-model", "gpt-5.4-mini",
                "--judge-effort", "low", "--knowledge-url", "http://k:1/", "--questions-only"});

        assertThat(c.judge()).isEqualTo(ModelProvider.OPENAI);
        assertThat(c.judgeModel()).isEqualTo("gpt-5.4-mini");
        assertThat(c.judgeEffort()).isEqualTo("low");
        assertThat(c.knowledgeUrl()).isEqualTo(URI.create("http://k:1"));
        assertThat(c.questionsOnly()).isTrue();
    }

    @Test
    void qwenMayNotJudgeItsOwnAnswers() {
        assertThatThrownBy(() -> EvalConfig.parse(new String[] {"--judge", "qwen"}))
                .hasMessageContaining("own answers");
    }

    @Test
    void rejectsBadValues() {
        assertThatThrownBy(() -> EvalConfig.parse(new String[] {"--top-k", "21"})).hasMessageContaining("--top-k");
        assertThatThrownBy(() -> EvalConfig.parse(new String[] {"--concurrency", "x"}))
                .hasMessageContaining("number");
        assertThatThrownBy(() -> EvalConfig.parse(new String[] {"--judge", "gemini"}))
                .hasMessageContaining("--judge");
        assertThatThrownBy(() -> EvalConfig.parse(new String[] {"--bogus", "1"})).hasMessageContaining("Unknown");
        assertThatThrownBy(() -> EvalConfig.parse(new String[] {"--out"})).hasMessageContaining("needs a value");
    }

    @Test
    void aJudgeNeedsItsKey() {
        EvalConfig c = EvalConfig.parse(new String[] {"--judge", "openai"});

        assertThatThrownBy(() -> RagEval.judgeClient(c, " ", "claude-key"))
                .hasMessageContaining("TRUSTSCF_OPENAI_API_KEY");
        assertThat(RagEval.judgeClient(c, "openai-key", null)).isNotNull();
    }

    @Test
    void theQuestionSetDefaultsToAllAndRejectsUnknownNames() {
        assertThat(EvalConfig.parse(new String[0]).set()).isEqualTo(EvalConfig.QuestionSet.ALL);
        assertThat(EvalConfig.parse(new String[] {"--set", "hard"}).set()).isEqualTo(EvalConfig.QuestionSet.HARD);
        assertThatThrownBy(() -> EvalConfig.parse(new String[] {"--set", "easy"}))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("--set");
    }
}
