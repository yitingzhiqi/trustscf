package io.github.yitingzhiqi.trustscf.riskagent.eval;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.yitingzhiqi.trustscf.riskagent.eval.EvalReports.Rate;
import io.github.yitingzhiqi.trustscf.riskagent.review.RiskAdvice;
import io.github.yitingzhiqi.trustscf.riskagent.review.RiskAdvice.Recommendation;
import io.github.yitingzhiqi.trustscf.riskagent.review.RiskAdvice.RiskLevel;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class EvalConsistencyTest {

    @Test
    void repeatedRunsThatAgreeOnEverythingAreConsistent() {
        var metrics = EvalConsistency.of(List.of(
                review("R-01", Recommendation.APPROVE, RiskLevel.LOW, "ok", true, "getOrder", "getFinancing"),
                review("R-01", Recommendation.APPROVE, RiskLevel.LOW, "ok", true, "getFinancing", "getOrder")));

        Rate all = Rate.of(1, 1);
        assertThat(metrics).isEqualTo(new EvalConsistency.Metrics(all, all, Rate.of(2, 2), all, all, all, Map.of()));
    }

    @Test
    void eachMeasureSeesOnlyItsOwnDifference() {
        var metrics = EvalConsistency.of(List.of(
                // Same advice, different risk level, wording and tools.
                review("R-01", Recommendation.REJECT, RiskLevel.HIGH, "a", true, "getOrder"),
                review("R-01", Recommendation.REJECT, RiskLevel.MEDIUM, "b", true, "getOrder", "askPolicy"),
                // Two of three agree; the rules accept both recommendations.
                review("R-02", Recommendation.REJECT, RiskLevel.HIGH, "c", true, "getOrder"),
                review("R-02", Recommendation.REJECT, RiskLevel.HIGH, "c", true, "getOrder"),
                review("R-02", Recommendation.MANUAL_REVIEW, RiskLevel.HIGH, "d", true, "getOrder"),
                // Not a financing review: only the general measures count it.
                run("Q-01", EvalTasks.Category.QUESTION, null, "e", true),
                run("Q-01", EvalTasks.Category.QUESTION, null, "e", false)));

        assertThat(metrics.recommendation()).isEqualTo(Rate.of(1, 2));
        assertThat(metrics.riskLevel()).isEqualTo(Rate.of(0, 2));
        assertThat(metrics.majority()).isEqualTo(Rate.of(4, 5));
        assertThat(metrics.verdict()).isEqualTo(Rate.of(2, 3));
        assertThat(metrics.tools()).isEqualTo(Rate.of(2, 3));
        assertThat(metrics.answer()).isEqualTo(Rate.of(1, 3));
        assertThat(metrics.unstable()).isEqualTo(Map.of("R-02", Map.of("REJECT", 2L, "MANUAL_REVIEW", 1L)));
    }

    @Test
    void runsWithoutAnAnswerNeverCountAsAgreement() {
        var metrics = EvalConsistency.of(List.of(
                run("R-01", EvalTasks.Category.REVIEW, null, null, false),
                run("R-01", EvalTasks.Category.REVIEW, null, null, false)));

        Rate none = Rate.of(0, 1);
        assertThat(metrics).isEqualTo(new EvalConsistency.Metrics(none, none, Rate.of(0, 2), none, none, none,
                Map.of("R-01", Map.of("NO_ANSWER", 2L))));
    }

    private static EvalReports.Run review(String task, Recommendation recommendation, RiskLevel level, String answer,
            boolean passed, String... tools) {
        return run(task, EvalTasks.Category.REVIEW,
                new RiskAdvice(recommendation, level, answer, List.of(), List.of(), null), answer, passed, tools);
    }

    private static EvalReports.Run run(String task, EvalTasks.Category category, RiskAdvice advice, String answer,
            boolean passed, String... tools) {
        var calls = List.of(tools).stream()
                .map(tool -> new EvalReports.ToolCall(1, "call", tool, "{}", false, 1)).toList();
        return new EvalReports.Run(0, task, category, "Test", 1, "qwen", "test-model", 1, calls, answer, advice,
                new EvalScore.Score(passed, List.of(), 0, 0, 0), null, null, 1, null, null);
    }
}
