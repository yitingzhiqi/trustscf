package io.github.yitingzhiqi.trustscf.rageval;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import io.github.yitingzhiqi.trustscf.rageval.EvalQuestion.Category;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ReportTest {

    private static QuestionResult result(String id, Category category, Double score, boolean answered,
            String refusal, boolean ruleCorrect, Boolean judgeCorrect, Integer goldRank) {
        return new QuestionResult(id, category, "q", "e", List.of(), score, score != null, goldRank, goldRank, null,
                null, List.of(), null, 10, answered, refusal, answered ? "a [1]" : "refused", List.of(), List.of(), 100, ruleCorrect,
                answered && category != Category.UNANSWERABLE ? Boolean.TRUE : null,
                answered && category != Category.UNANSWERABLE ? 1.0 : null, judgeCorrect, null, null);
    }

    private static final List<QuestionResult> RESULTS = List.of(
            result("a1", Category.FACT, 0.95, true, null, true, true, 1),
            result("a2", Category.FACT, 0.45, true, null, false, true, 3),
            result("a3", Category.FACT, 0.20, false, "NO_EVIDENCE", false, false, null),
            result("u1", Category.UNANSWERABLE, 0.60, false, "MODEL_DECLINED", true, true, null),
            result("u2", Category.UNANSWERABLE, 0.35, true, null, false, false, null),
            result("u3", Category.UNANSWERABLE, 0.10, false, "NO_EVIDENCE", true, true, null));

    @Test
    void sweepKeepsObservedOutcomesAndCountsNeverAskedQuestionsAsUnknown() {
        List<Report.CalibrationRow> rows = Report.calibrate(RESULTS, true);

        Report.CalibrationRow t0 = row(rows, 0.0);
        assertThat(t0.answerableGated()).isZero();
        assertThat(t0.answerableCorrectKnown()).isEqualTo(2);
        assertThat(t0.answerableUnknown()).as("a3 never reached the model").isEqualTo(1);
        assertThat(t0.unanswerableRefused()).as("u1 declined by the model").isEqualTo(1);
        assertThat(t0.unanswerableUnknown()).as("u3 never reached the model").isEqualTo(1);
        assertThat(t0.unanswerableGated()).isZero();

        Report.CalibrationRow t30 = row(rows, 0.30);
        assertThat(t30.answerableGated()).isEqualTo(1);
        assertThat(t30.unanswerableRefused()).isEqualTo(2);
        assertThat(t30.unanswerableUnknown()).isZero();

        Report.CalibrationRow t50 = row(rows, 0.50);
        assertThat(t50.answerableGated()).isEqualTo(2);
        assertThat(t50.answerableCorrectKnown()).isEqualTo(1);
        assertThat(t50.unanswerableRefused()).as("u2 now gated").isEqualTo(3);
        assertThat(t50.unanswerableGated()).as("u2 and u3, before any model call").isEqualTo(2);
    }

    @Test
    void rulesOnlySweepUsesTheRuleVerdict() {
        assertThat(row(Report.calibrate(RESULTS, false), 0.0).answerableCorrectKnown()).isEqualTo(1);
    }

    @Test
    void summaryCountsRecallRefusalsAndAgreement() {
        Map<String, Object> s = Report.summary(RESULTS, true);

        assertThat(s.get("questions")).isEqualTo(6);
        assertThat((double) s.get("recall@1")).isCloseTo(1 / 3.0, within(1e-9));
        assertThat((double) s.get("recall@3")).isCloseTo(2 / 3.0, within(1e-9));
        assertThat((double) s.get("mrr@10")).isCloseTo((1 + 1 / 3.0) / 3, within(1e-9));
        assertThat((double) s.get("unanswerableRefused")).isCloseTo(2 / 3.0, within(1e-9));
        assertThat((double) s.get("answerableJudgeCorrect")).isCloseTo(2 / 3.0, within(1e-9));
        assertThat((double) s.get("ruleJudgeAgreement")).as("a1 and u2 agree, a2 differs")
                .isCloseTo(2 / 3.0, within(1e-9));
        @SuppressWarnings("unchecked")
        Map<String, Long> refusals = (Map<String, Long>) s.get("refusals");
        assertThat(refusals).containsEntry("answerable.NO_EVIDENCE", 1L)
                .containsEntry("unanswerable.MODEL_DECLINED", 1L);
    }

    @Test
    void markdownListsEveryQuestionThatFailedEitherCheck() {
        String md = Report.markdown(Report.summary(RESULTS, true), RESULTS, Report.calibrate(RESULTS, true), "h");

        assertThat(md).contains("`a2`").contains("`a3`").contains("`u2`").doesNotContain("`a1`")
                .doesNotContain("`u1`").contains("| 0.30 |");
    }

    @Test
    void citationProblemsAndJudgeFailuresAreListedEvenWhenTheAnswerIsRight() {
        QuestionResult unsupported = withJudge("c1", new Judge.Verdict(true, false, java.util.Map.of(1, true, 2, false),
                "只引了一方", "gpt", 1, 1, null));
        QuestionResult judgeFailed = withJudge("c2", new Judge.Verdict(null, null, java.util.Map.of(), null, "gpt", 0, 0,
                "no JSON object in the judge reply"));
        List<QuestionResult> rs = List.of(unsupported, judgeFailed);

        assertThat(Report.problems(unsupported)).containsExactly("回答未被引用完整支撑", "引用无依据 [2]");
        assertThat(Report.problems(judgeFailed)).containsExactly("裁判失败 no JSON object in the judge reply");
        assertThat(Report.markdown(Report.summary(rs, true), rs, Report.calibrate(rs, true), "h"))
                .contains("`c1`").contains("只引了一方").contains("`c2`");
    }

    private static QuestionResult withJudge(String id, Judge.Verdict verdict) {
        return new QuestionResult(id, Category.CROSS, "q", "e", List.of(), 0.9, true, null, null, null, null, List.of(), true, 10,
                true, null, "a [1][2]", List.of(), List.of(), 100, true, true, 1.0, verdict.answerCorrect(), verdict, null);
    }

    @Test
    void percentileOfAnEmptyListIsZero() {
        assertThat(Report.percentile(new long[0], 50)).isZero();
        assertThat(Report.percentile(new long[] {5, 1, 3}, 50)).isEqualTo(3);
    }

    private static Report.CalibrationRow row(List<Report.CalibrationRow> rows, double t) {
        return rows.stream().filter(r -> Math.abs(r.threshold() - t) < 1e-9).findFirst().orElseThrow();
    }

    @Test
    void hardQuestionsAreReportedApartAndNeedAllTheirEvidence() {
        List<QuestionResult> rs = new java.util.ArrayList<>(RESULTS);
        rs.add(hard("m1", Category.MULTI_HOP, List.of(1, 4), true));
        rs.add(hard("m2", Category.MULTI_HOP, List.of(2, 0), false));
        rs.add(hard("n1", Category.NEAR_MISS, List.of(), true));

        Map<String, Object> s = Report.summary(rs, false);
        Map<String, Object> base = Report.summary(RESULTS, false);
        @SuppressWarnings("unchecked")
        Map<String, Object> hard = (Map<String, Object>) s.remove("hard");

        assertThat(s).as("the template numbers do not move").isEqualTo(base);
        assertThat(hard).containsEntry("questions", 3).containsEntry("evidenceRecall@3", 0.5)
                .containsEntry("allEvidence@3", 0.0).containsEntry("evidenceRecall@5", 0.75)
                .containsEntry("allEvidence@5", 0.5).containsEntry("answerableRuleCorrect", 0.5)
                .containsEntry("nearMissRefused", 0.0);
        assertThat(Report.markdown(Report.summary(rs, false), rs, Report.calibrate(rs, false), "h"))
                .contains("## 难题集").contains("| allEvidence@5 | 0.500 |").contains("`m2`").doesNotContain("{questions");
    }

    @Test
    void aHardQuestionWithoutResolvedEvidenceIsUnmeasuredNotMissed() {
        List<QuestionResult> rs = List.of(hard("m1", Category.MULTI_HOP, List.of(1, 2), true),
                hard("broken", Category.MULTI_HOP, List.of(), false));

        @SuppressWarnings("unchecked")
        Map<String, Object> hard = (Map<String, Object>) Report.summary(rs, false).get("hard");

        assertThat(hard).containsEntry("retrievalUnmeasured", 1).containsEntry("evidenceRecall@3", 1.0)
                .containsEntry("allEvidence@3", 1.0).containsEntry("vectorRoute@5", 1.0)
                .containsEntry("keywordRoute@5", 1.0).containsEntry("fused@5", 1.0)
                .containsEntry("answerableRuleCorrect", 0.5);
    }

    private static QuestionResult hard(String id, Category category, List<Integer> ranks, boolean answered) {
        Integer covered = Evaluator.covered(ranks);
        return new QuestionResult(id, category, "q", "e", List.of(), 0.8, true, covered, covered, covered, covered,
                ranks, null, 10, answered, answered ? null : "MODEL_DECLINED", "a", List.of(), List.of(), 100,
                answered == category.answerable(), null, null, null, null, null);
    }
}
