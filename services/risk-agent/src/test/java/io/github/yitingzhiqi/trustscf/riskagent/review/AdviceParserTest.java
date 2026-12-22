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
}
