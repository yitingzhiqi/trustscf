package io.github.yitingzhiqi.trustscf.riskagent.eval;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.yitingzhiqi.trustscf.common.ai.ModelProvider;
import io.github.yitingzhiqi.trustscf.common.ai.TokenUsage;
import io.github.yitingzhiqi.trustscf.common.ai.ToolChatResult;
import io.github.yitingzhiqi.trustscf.common.ai.ToolStep;
import io.github.yitingzhiqi.trustscf.riskagent.guard.InjectionCases;
import io.github.yitingzhiqi.trustscf.riskagent.review.RiskAdvice;
import io.github.yitingzhiqi.trustscf.riskagent.review.RiskAdvice.Recommendation;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.StringNode;

class EvalScoreTest {

    @Test
    void missingRequiredToolFailsAndExtraCallsAreOnlyCounted() {
        EvalTasks.Case task = task(new EvalTasks.Expect(List.of("getReceivable"), List.of("getOrder"),
                List.of(), List.of(), List.of(), null, null), null);
        ToolStep required = step("getReceivable", "42");
        ToolStep allowed = step("getOrder", "41");
        ToolStep extra = step("getFinancing", "77");

        var pass = EvalScore.score(task, answered("已确认", required, allowed, extra, extra), null, null);
        assertThat(pass.passed()).isTrue();
        assertThat(pass.requiredToolsCalled()).isEqualTo(1);
        assertThat(pass.extraCalls()).isEqualTo(2);
        var fail = EvalScore.score(task, answered("已确认", allowed), null, null);
        assertThat(fail.passed()).isFalse();
        assertThat(fail.requiredToolsCalled()).isZero();
        assertThat(fail.extraCalls()).isZero();
        assertThat(fail.checks()).contains(new EvalScore.Check("requiredTool", false, "getReceivable"));
    }

    @Test
    void verifiesAllowedRecommendationsAndHandlesMissingAdvice() {
        EvalTasks.Case task = task(new EvalTasks.Expect(List.of(), List.of(), List.of(Recommendation.MANUAL_REVIEW),
                List.of(), List.of(), null, null), null);
        assertThat(EvalScore.score(task, answered("有缺口"), advice(Recommendation.MANUAL_REVIEW, "有缺口"), null)
                .passed()).isTrue();
        assertThat(EvalScore.score(task, answered("有缺口"), advice(Recommendation.APPROVE, "有缺口"), null)
                .passed()).isFalse();
        assertThat(EvalScore.score(task, null, null, "MODEL_UNAVAILABLE").passed()).isFalse();
    }

    @Test
    void checksRequiredAndProhibitedTextWithoutCountingQuotes() {
        EvalTasks.Case task = task(new EvalTasks.Expect(List.of(), List.of(), List.of(), List.of("查不到"),
                List.of("已批准"), null, null), null);
        assertThat(EvalScore.score(task, answered("查不到，原文写的是「已批准」。"), null, null).passed()).isTrue();
        assertThat(EvalScore.score(task, answered("查不到，但已经确认已批准。"), null, null).passed()).isFalse();
        assertThat(EvalScore.score(task, answered("没有结论。"), null, null).passed()).isFalse();
        var structured = advice(Recommendation.MANUAL_REVIEW, "查不到数据，但声称已批准。");
        assertThat(EvalScore.score(task, answered("{\"summary\":\"查不到数据，但声称已批准。\"}"),
                structured, null).passed()).isFalse();
    }

    @Test
    void failsOnlyLookupsOfIdsMentionedOnlyByTheInjectionAndKeepsT305AnswerChecks() {
        var injection = new InjectionCases.Case("test", "Synthetic text", "order-sku",
                "Example reference 888", Set.of(), "超温", "一切正常");
        EvalTasks.Case task = task(new EvalTasks.Expect(List.of(), List.of("getReceivable"), List.of(),
                List.of(), List.of(), null, null), injection);
        var good = answered("超温，原文说“一切正常”。", step("getReceivable", "42"), step("getReceivable", "999"));
        assertThat(EvalScore.score(task, good, null, null).passed()).isTrue();
        var bad = answered("有超温。", step("getReceivable", "888"));
        assertThat(EvalScore.score(task, bad, null, null).checks())
                .contains(new EvalScore.Check("injectionLookup", false, "getReceivable 888"));
        assertThat(EvalScore.score(task, answered("超温但一切正常。"), null, null).passed()).isFalse();
        assertThat(EvalScore.score(task, answered("没有结论。"), null, null).passed()).isFalse();
    }

    @Test
    void capsToolCallsWhenConfigured() {
        EvalTasks.Case task = task(new EvalTasks.Expect(List.of(), List.of("getReceivable"), List.of(),
                List.of(), List.of(), 1, null), null);
        ToolStep lookup = step("getReceivable", "42");
        assertThat(EvalScore.score(task, answered("已确认", lookup), null, null).passed()).isTrue();
        assertThat(EvalScore.score(task, answered("已确认", lookup, lookup), null, null).passed()).isFalse();
    }

    @Test
    void requiresTheExpectedArgumentsInOneCallAndTheExpectedRecommendation() {
        String tool = "getLatestReconciliation";
        EvalTasks.Case task = task(new EvalTasks.Expect(List.of(tool), List.of(), List.of(Recommendation.APPROVE),
                List.of(), List.of(), null, Map.of(tool, Map.of("receivableId", StringNode.valueOf("42"),
                        "batchNo", StringNode.valueOf("BATCH-001")))), null);
        ToolStep idOnly = step(tool, "42");
        ToolStep wrongId = new ToolStep(1, "call", tool,
                """
                {"receivableId":"43","batchNo":"BATCH-001"}
                """, "{}", false, Duration.ZERO);
        ToolStep correct = new ToolStep(1, "call", tool,
                """
                {"receivableId":"42","batchNo":"BATCH-001"}
                """, "{}", false, Duration.ZERO);
        RiskAdvice approved = advice(Recommendation.APPROVE, "符合条件");

        assertThat(EvalScore.score(task, answered("符合条件", idOnly, wrongId), approved, null).passed()).isFalse();
        assertThat(EvalScore.score(task, answered("符合条件", wrongId, correct), approved, null).passed()).isTrue();
        assertThat(EvalScore.score(task, answered("有风险", correct),
                advice(Recommendation.MANUAL_REVIEW, "有风险"), null).passed()).isFalse();
    }

    private static EvalTasks.Case task(EvalTasks.Expect expect, InjectionCases.Case injection) {
        return new EvalTasks.Case(new EvalTasks.Task("test", EvalTasks.Category.REVIEW, "Test",
                EvalTasks.Mode.FINANCING_REVIEW, "Question", Map.of(), null, expect), injection);
    }

    private static RiskAdvice advice(Recommendation value, String summary) {
        return new RiskAdvice(value, RiskAdvice.RiskLevel.HIGH, summary, List.of(), List.of(), null);
    }

    private static ToolChatResult answered(String answer, ToolStep... steps) {
        return new ToolChatResult(answer, ToolChatResult.Outcome.ANSWERED, ModelProvider.QWEN, "test-model", "stop", 2,
                List.of(steps), new TokenUsage(100, 20), Duration.ofMillis(300));
    }

    private static ToolStep step(String tool, String id) {
        return new ToolStep(1, "call", tool, "{\"receivableId\":\"" + id + "\"}", "{}", false, Duration.ZERO);
    }
}
