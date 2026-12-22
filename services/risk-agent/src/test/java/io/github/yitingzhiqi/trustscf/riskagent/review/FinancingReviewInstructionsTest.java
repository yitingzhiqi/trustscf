package io.github.yitingzhiqi.trustscf.riskagent.review;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class FinancingReviewInstructionsTest {

    @Test
    void asksForTheFactsBeforeTheRecommendationAndForTheOnlyStringListLast() {
        // Advice first made the model argue for it afterwards; a list of strings followed by another field is where
        // Qwen misplaced a quote in about one review in ten (ADR-0035).
        assertThat(FinancingReviewService.INSTRUCTIONS)
                .containsPattern("(?s)\"evidence\":.*\"summary\":.*\"recommendation\":.*\"riskLevel\":.*\"reasons\":\\[[^]]*]}");
    }

    @Test
    void leavesNumericComparisonsToTheTool() {
        assertThat(FinancingReviewService.INSTRUCTIONS).containsPattern("(?s)compareWithLimit.*exceeds.*不要自己比较");
    }

    @Test
    void passesTheReceivableIdAndTreatsMissingPaymentsAccordingToDueStatus() {
        assertThat(FinancingReviewService.INSTRUCTIONS)
                .containsPattern("本次应收账款.*receivableId.*getLatestReconciliation")
                .containsPattern("MISSING_PAYMENT.*paymentDue.*NOT_YET_DUE.*正常状态.*不算风险.*MANUAL_REVIEW")
                .containsPattern("1\\. REJECT.*OVERDUE")
                .containsPattern("(?s)2\\. MANUAL_REVIEW.*UNKNOWN.*3\\. APPROVE");
    }
}
