package io.github.yitingzhiqi.trustscf.riskagent.review;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.yitingzhiqi.trustscf.common.ai.ModelProvider;
import io.github.yitingzhiqi.trustscf.common.ai.TokenUsage;
import io.github.yitingzhiqi.trustscf.common.ai.ToolChatResult;
import io.github.yitingzhiqi.trustscf.common.ai.ToolStep;
import io.github.yitingzhiqi.trustscf.riskagent.review.RiskAdvice.Downgrade;
import io.github.yitingzhiqi.trustscf.riskagent.review.RiskAdvice.Recommendation;
import io.github.yitingzhiqi.trustscf.riskagent.review.RiskAdvice.RiskLevel;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;

class AdviceParserTest {

    static final ToolStep FINANCING = step("getFinancing", false,
            "{\"id\":\"7\",\"amount\":98000.00,\"status\":\"REQUESTED\"}");
    static final ToolStep TEMPERATURE = step("getBatchTemperature", false,
            "{\"batchNo\":\"B-1\",\"excursionReadings\":12,\"maxCelsius\":9.5,\"note\":\"超温 12 次\"}");

    static ToolStep step(String tool, boolean failed, String result) {
        return new ToolStep(1, "c", tool, "{}", result, failed, Duration.ofMillis(5));
    }

    static ToolChatResult run(String answer, ToolStep... steps) {
        return new ToolChatResult(answer, ToolChatResult.Outcome.ANSWERED, ModelProvider.QWEN, "qwen-plus", "stop", 3,
                List.of(steps), new TokenUsage(100, 50), Duration.ofSeconds(1));
    }

    static String answer(String recommendation, String evidence) {
        return """
                {"recommendation":"%s","riskLevel":"high","summary":"该批货物超温，建议拒绝。",
                 "reasons":["运输途中超温 12 次"],"evidence":[%s]}""".formatted(recommendation, evidence);
    }

    @Test
    void verifiedEvidenceKeepsTheRecommendation() {
        RiskAdvice advice = AdviceParser.parse(run("```json\n" + answer("REJECT",
                "{\"tool\":\"getBatchTemperature\",\"field\":\"excursionReadings\",\"value\":12},"
                        + "{\"tool\":\"getFinancing\",\"field\":\"amount\",\"value\":\"98000\"}") + "\n```",
                FINANCING, TEMPERATURE));

        assertThat(advice.recommendation()).isEqualTo(Recommendation.REJECT);
        assertThat(advice.riskLevel()).isEqualTo(RiskLevel.HIGH);
        assertThat(advice.downgrade()).isNull();
        assertThat(advice.evidence()).allMatch(RiskAdvice.Evidence::verified).hasSize(2);
        assertThat(advice.reasons()).containsExactly("运输途中超温 12 次");
    }

    @Test
    void anInventedValueTurnsTheRecommendationIntoManualReview() {
        RiskAdvice advice = AdviceParser.parse(run(answer("APPROVE",
                "{\"tool\":\"getBatchTemperature\",\"field\":\"excursionReadings\",\"value\":\"0\"}"), TEMPERATURE));

        assertThat(advice.recommendation()).isEqualTo(Recommendation.MANUAL_REVIEW);
        assertThat(advice.downgrade()).isEqualTo(Downgrade.UNVERIFIED_EVIDENCE);
        assertThat(advice.evidence()).singleElement().extracting(RiskAdvice.Evidence::verified).isEqualTo(false);
    }

    @Test
    void evidenceFromAToolThatWasNotCalledOrFailedIsNotVerified() {
        ToolStep failed = step("getLatestReconciliation", true, "ERROR: reconciliation 3 not found");
        RiskAdvice advice = AdviceParser.parse(run(answer("APPROVE",
                "{\"tool\":\"getLatestReconciliation\",\"field\":\"error\",\"value\":\"not found\"},"
                        + "{\"tool\":\"getOrder\",\"field\":\"status\",\"value\":\"REQUESTED\"}"), failed, FINANCING));

        assertThat(advice.recommendation()).isEqualTo(Recommendation.MANUAL_REVIEW);
        assertThat(advice.evidence()).noneMatch(RiskAdvice.Evidence::verified);
    }

    @Test
    void aListOrObjectAsValueIsKeptUnverifiedInsteadOfFailingTheAnswer() {
        // Seen with qwen-plus on 2026-12-11: a whole excursion window quoted as the value.
        RiskAdvice advice = AdviceParser.parse(run(answer("REJECT",
                "{\"tool\":\"getBatchTemperature\",\"field\":\"excursionReadings\",\"value\":12},"
                        + "{\"tool\":\"getBatchTemperature\",\"field\":\"windows\",\"value\":[{\"max\":9.5}]}"),
                TEMPERATURE));

        assertThat(advice.downgrade()).isEqualTo(Downgrade.UNVERIFIED_EVIDENCE);
        assertThat(advice.evidence()).extracting(RiskAdvice.Evidence::verified).containsExactly(true, false);
        assertThat(advice.evidence().get(1).value()).isEqualTo("[{\"max\":9.5}]");
    }

    @Test
    void aNullValueIsKeptUnverifiedInsteadOfFailingTheAnswer() {
        // Seen with qwen-plus in T611: "paymentDue": null cited as a fact.
        String cited = "{\"tool\":\"getFinancing\",\"field\":\"amount\",\"value\":null}";
        RiskAdvice review = AdviceParser.parse(run(answer("MANUAL_REVIEW", cited), FINANCING));
        RiskAdvice approval = AdviceParser.parse(run(answer("APPROVE", cited), FINANCING));

        assertThat(review.downgrade()).isNull();
        assertThat(review.evidence()).singleElement()
                .satisfies(e -> assertThat(e.value()).isEqualTo("null"))
                .satisfies(e -> assertThat(e.verified()).isFalse());
        assertThat(approval.recommendation()).isEqualTo(Recommendation.MANUAL_REVIEW);
        assertThat(approval.downgrade()).isEqualTo(Downgrade.UNVERIFIED_EVIDENCE);
    }

    @Test
    void approvalWithoutAnyEvidenceIsNotKept() {
        RiskAdvice advice = AdviceParser.parse(run(answer("APPROVE", ""), FINANCING));

        assertThat(advice.recommendation()).isEqualTo(Recommendation.MANUAL_REVIEW);
        assertThat(advice.downgrade()).isEqualTo(Downgrade.UNVERIFIED_EVIDENCE);
    }

    @Test
    void manualReviewNeedsNoEvidence() {
        RiskAdvice advice = AdviceParser.parse(run(answer("MANUAL_REVIEW", ""), FINANCING));

        assertThat(advice.recommendation()).isEqualTo(Recommendation.MANUAL_REVIEW);
        assertThat(advice.downgrade()).isNull();
    }

    @Test
    void valuesMatchWholeTokensOnly() {
        assertThat(AdviceParser.containsToken("{\"amount\":98000.00}", "98000")).isFalse();
        assertThat(AdviceParser.verified(List.of(FINANCING), "getFinancing", "amount", "98000")).isTrue();
        assertThat(AdviceParser.verified(List.of(FINANCING), "getFinancing", "amount", "9800")).isFalse();
        assertThat(AdviceParser.verified(List.of(FINANCING), "getFinancing", "status", "REQUEST")).isFalse();
        assertThat(AdviceParser.verified(List.of(TEMPERATURE), "getBatchTemperature", "note", "超温")).isTrue();
        assertThat(AdviceParser.verified(List.of(TEMPERATURE), "getBatchTemperature", "readings[0].maxCelsius", "9.5"))
                .isTrue();
    }

    @Test
    void theFieldNameMustBeInTheResultToo() {
        assertThat(AdviceParser.verified(List.of(FINANCING), "getFinancing", "approvedAmount", "98000")).isFalse();
    }

    @Test
    void theFieldMustNameARealPropertyNotAnIndexOrAValue() {
        assertThat(AdviceParser.verified(List.of(FINANCING), "getFinancing", "[0]", "98000")).isFalse();
        assertThat(AdviceParser.verified(List.of(FINANCING), "getFinancing", "0", "98000")).isFalse();
        // "REQUESTED" is a value in the result, not a property name.
        assertThat(AdviceParser.verified(List.of(FINANCING), "getFinancing", "REQUESTED", "98000")).isFalse();
        // A nested property counts.
        ToolStep nested = step("getLatestReconciliation", false, "{\"discrepancies\":[{\"kind\":\"AMOUNT\",\"delta\":250}]}");
        assertThat(AdviceParser.verified(List.of(nested), "getLatestReconciliation", "discrepancies[0].delta", "250"))
                .isTrue();
    }

    @Test
    void unreadableAnswersBecomeManualReview() {
        for (String bad : new String[] {"可以批准。", "{\"recommendation\":\"MAYBE\",\"riskLevel\":\"LOW\","
                + "\"summary\":\"x\",\"reasons\":[],\"evidence\":[]}", "[1,2]", "{not json}",
                answer("APPROVE", "{\"tool\":\"getFinancing\",\"field\":\"amount\"}"),
                "{\"recommendation\":\"REJECT\",\"riskLevel\":\"LOW\",\"summary\":\"" + "长".repeat(1001)
                        + "\",\"reasons\":[],\"evidence\":[]}"}) {
            RiskAdvice advice = AdviceParser.parse(run(bad, FINANCING));
            assertThat(advice.recommendation()).as(bad).isEqualTo(Recommendation.MANUAL_REVIEW);
            assertThat(advice.downgrade()).as(bad).isEqualTo(Downgrade.UNREADABLE);
        }
    }

    @Test
    void aRunThatHitTheTurnLimitHasNoAdvice() {
        var limited = new ToolChatResult(null, ToolChatResult.Outcome.TURN_LIMIT, ModelProvider.QWEN, "qwen-plus",
                "tool_calls", 8, List.of(FINANCING), new TokenUsage(1, 1), Duration.ofSeconds(1));

        RiskAdvice advice = AdviceParser.parse(limited);

        assertThat(advice.recommendation()).isEqualTo(Recommendation.MANUAL_REVIEW);
        assertThat(advice.downgrade()).isEqualTo(Downgrade.TURN_LIMIT);
    }

    // ---- T612: quoted text, comparisons and hard limits

    static final ToolStep POLICY = step("askPolicy", false, """
            {"answered":true,"answer":"融资比例不超过 **80%**（含 80%）[1]。","citations":[{"number":1,\
            "text":"资金方应当在审批前核对超温窗口的链上存证，\\n确认“货物质量”后再决定是否融资；超温读数较多时，原则上不予融资。"}]}""");

    private static boolean quoted(String value) {
        return AdviceParser.verified(List.of(POLICY), "askPolicy", "citations[0].text", value);
    }

    @Test
    void aQuoteMayDifferInLayoutButNotInWords() {
        assertThat(quoted("核对超温窗口的链上存证，\n确认“货物质量”后再决定")).isTrue();
        assertThat(quoted("核对超温窗口的链上存证，确认\"货物质量\"后再决定")).isTrue();
        assertThat(quoted("融资比例不超过 80％（含80%）。")).isTrue();
        assertThat(quoted("资金方应当在审批前核对超温窗口的链上存证…超温读数较多时，原则上不予融资。")).isTrue();

        assertThat(quoted("融资比例不超过 90%（含 90%）")).isFalse();
        assertThat(quoted("超温读数较多时，原则上可以融资")).isFalse();
        // Out of order, joined from two passages, or fragments too short to mean anything.
        assertThat(quoted("超温读数较多时，原则上不予融资…资金方应当在审批前核对")).isFalse();
        assertThat(quoted("融资比例不超过 80%…原则上不予融资")).isFalse();
        assertThat(quoted("资金方…融资")).isFalse();
        assertThat(quoted("…")).isFalse();
    }

    @Test
    void aComparisonCountsOnlyWhenItsNumbersCameFromOtherTools() {
        ToolStep real = step("compareWithLimit", false,
                "{\"value\":98000,\"limit\":80,\"percentOf\":null,\"relation\":\"ABOVE\",\"exceeds\":true}");
        ToolStep invented = step("compareWithLimit", false,
                "{\"value\":98000,\"limit\":95,\"percentOf\":null,\"relation\":\"ABOVE\",\"exceeds\":true}");

        assertThat(AdviceParser.verified(List.of(FINANCING, POLICY, real), "compareWithLimit", "relation", "ABOVE"))
                .isTrue();
        assertThat(AdviceParser.verified(List.of(FINANCING, POLICY, invented), "compareWithLimit", "relation", "ABOVE"))
                .isFalse();
        assertThat(AdviceParser.verified(List.of(real), "compareWithLimit", "relation", "ABOVE")).isFalse();
    }

    private static ToolStep financing(String amount) {
        return step("getFinancing", false,
                "{\"id\":\"7\",\"receivableId\":\"3\",\"amount\":" + amount + ",\"status\":\"REQUESTED\"}");
    }

    private static ToolStep reconciliation(String receivableId) {
        return new ToolStep(1, "c", "getLatestReconciliation", "{\"receivableId\":\"" + receivableId + "\"}",
                "{\"discrepancies\":[{\"type\":\"MISSING_PAYMENT\",\"paymentDue\":\"OVERDUE\"}]}", false, Duration.ZERO);
    }

    private static final ToolStep RECEIVABLE = step("getReceivable", false, "{\"id\":\"3\",\"amount\":98000.00}");
    private static final String FINANCING_CITED =
            "{\"tool\":\"getFinancing\",\"field\":\"status\",\"value\":\"REQUESTED\"}";

    @Test
    void aBrokenHardLimitIsRejectedWhateverTheModelAdvised() {
        for (String advised : new String[] {"APPROVE", "MANUAL_REVIEW"}) {
            RiskAdvice advice = AdviceParser.parse(run(answer(advised, FINANCING_CITED), financing("98000.01"),
                    RECEIVABLE), 3, 7);
            assertThat(advice.recommendation()).isEqualTo(Recommendation.REJECT);
            assertThat(advice.riskLevel()).isEqualTo(RiskLevel.HIGH);
            assertThat(advice.downgrade()).isNull();
            assertThat(advice.reasons().getFirst()).isEqualTo("系统规则：融资金额 98000.01 超过应收金额 98000.0");
            assertThat(advice.summary()).startsWith("系统规则：").contains("模型的原结论");
            assertThat(advice.evidence()).hasSize(3).allMatch(RiskAdvice.Evidence::verified);
        }
        assertThat(AdviceParser.parse(run(answer("APPROVE", FINANCING_CITED), financing("1.00"), RECEIVABLE,
                reconciliation("3")), 3, 7).recommendation()).isEqualTo(Recommendation.REJECT);
    }

    @Test
    void hardLimitsIgnoreEqualAmountsOtherRecordsAndFailedCalls() {
        List<List<ToolStep>> fine = List.of(
                List.of(financing("98000.00"), RECEIVABLE),
                List.of(financing("1.00"), RECEIVABLE, reconciliation("4")),
                List.of(financing("99000.00"), step("getReceivable", false, "{\"id\":\"4\",\"amount\":5.00}")),
                List.of(financing("99000.00"), step("getReceivable", true, "ERROR: not found")));
        for (List<ToolStep> steps : fine) {
            RiskAdvice advice = AdviceParser.parse(run(answer("APPROVE", FINANCING_CITED),
                    steps.toArray(ToolStep[]::new)), 3, 7);
            assertThat(advice.recommendation()).as("%s", steps).isEqualTo(Recommendation.APPROVE);
        }
    }

    @Test
    void aBrokenLimitIsFoundInsideTheInjectionEnvelopeAndKeepsUnverifiedAdviceWithAPerson() {
        ToolStep wrapped = step("getFinancing", false, "{\"securityNotice\":\"n\",\"signals\":[],\"data\":"
                + financing("99000.00").result() + "}");
        RiskAdvice advice = AdviceParser.parse(run(answer("APPROVE",
                "{\"tool\":\"getFinancing\",\"field\":\"status\",\"value\":\"APPROVED\"}"), wrapped, RECEIVABLE), 3, 7);

        assertThat(advice.recommendation()).isEqualTo(Recommendation.MANUAL_REVIEW);
        assertThat(advice.downgrade()).isEqualTo(Downgrade.UNVERIFIED_EVIDENCE);
        assertThat(advice.reasons().getFirst()).contains("超过应收金额");
    }

    private static ToolStep batch(int total, int worstWindow) {
        return step("getBatchTemperature", false, "{\"batchNo\":\"B-1\",\"excursionReadings\":" + total
                + ",\"maxExcursionReadingsPerWindow\":" + worstWindow + "}");
    }

    private static ToolStep compared(int value, int limit) {
        return step("compareWithLimit", false, "{\"value\":" + value + ",\"limit\":" + limit
                + ",\"percentOf\":null,\"exceeds\":" + (value > limit) + "}");
    }

    @Test
    void excursionsNeedAComparisonWithAPolicyLimitBeforeAnApproval() {
        ToolStep limitThree = step("askPolicy", false, "{\"answer\":\"单个窗口超温读数超过 3 条的，须复核\"}");
        List<List<ToolStep>> approved = List.of(
                List.of(batch(0, 0), limitThree),
                List.of(batch(3, 3), limitThree, compared(3, 3)),
                List.of(batch(6, 3), limitThree, compared(3, 3)));
        List<List<ToolStep>> review = List.of(
                List.of(batch(26, 26), limitThree), // never compared: seen in the P3 demo
                List.of(batch(4, 4), limitThree, compared(4, 3)),
                List.of(step("getBatchTemperature", false, batch(3, 3).result().replace("{", "{\"truncated\":true,")),
                        limitThree, compared(3, 3)), // later windows were not read
                List.of(batch(4, 4), limitThree, compared(3, 3)), // not this batch's number
                List.of(batch(4, 4), limitThree, compared(4, 50)), // no policy says 50
                List.of(batch(2, 2), step("askPolicy", false, "{\"answer\":\"超温较多时不予融资 [3]\","
                        + "\"citations\":[{\"number\":3,\"version\":3}]}"), compared(2, 3))); // 3 is only a mark
        for (List<ToolStep> steps : approved) {
            assertThat(excursionAdvice("APPROVE", steps).recommendation()).as("%s", steps)
                    .isEqualTo(Recommendation.APPROVE);
        }
        for (List<ToolStep> steps : review) {
            RiskAdvice advice = excursionAdvice("APPROVE", steps);
            assertThat(advice.recommendation()).as("%s", steps).isEqualTo(Recommendation.MANUAL_REVIEW);
            assertThat(advice.riskLevel()).isEqualTo(RiskLevel.MEDIUM);
            assertThat(advice.reasons().getFirst()).contains("条超温读数");
            // The rule only stops approvals; it never softens or rewrites other advice.
            assertThat(excursionAdvice("REJECT", steps).reasons()).containsExactly("运输途中超温 12 次");
            assertThat(excursionAdvice("MANUAL_REVIEW", steps).reasons()).containsExactly("运输途中超温 12 次");
        }
    }

    @Test
    void excursionsOfAnotherBatchDoNotCountOnceTheOwnBatchIsKnown() {
        ToolStep receivable = step("getReceivable", false, "{\"id\":\"3\",\"orderId\":\"9\",\"amount\":98000.00}");
        ToolStep own = step("getBatchTemperature", false, "{\"batchNo\":\"B-2\",\"excursionReadings\":0}");
        ToolStep order = step("getOrder", false, "{\"id\":\"9\",\"batchNo\":\"B-2\"}");

        assertThat(excursionAdvice("APPROVE", List.of(receivable, order, own, batch(26, 26))).recommendation())
                .isEqualTo(Recommendation.APPROVE);
        // Not known which batch is the financing's own: the warm one may be it.
        ToolStep otherOrder = step("getOrder", false, "{\"id\":\"8\",\"batchNo\":\"B-2\"}");
        for (List<ToolStep> steps : List.of(List.of(order, own, batch(26, 26)),
                List.of(receivable, otherOrder, own, batch(26, 26)),
                List.of(receivable, step("getOrder", false, "{\"id\":\"9\",\"batchNo\":\"B-1\"}"), own, batch(26, 26)))) {
            assertThat(excursionAdvice("APPROVE", steps).recommendation()).as("%s", steps)
                    .isEqualTo(Recommendation.MANUAL_REVIEW);
        }
    }

    private static RiskAdvice excursionAdvice(String advised, List<ToolStep> steps) {
        List<ToolStep> all = new java.util.ArrayList<>(steps);
        all.add(financing("1.00"));
        return AdviceParser.parse(run(answer(advised, FINANCING_CITED), all.toArray(ToolStep[]::new)), 3, 7);
    }

    @Test
    void anUnreadableAnswerStaysUnreadable() {
        assertThat(AdviceParser.parse(run("批准", financing("99000.00"), RECEIVABLE), 3, 7).downgrade())
                .isEqualTo(Downgrade.UNREADABLE);
    }
}
