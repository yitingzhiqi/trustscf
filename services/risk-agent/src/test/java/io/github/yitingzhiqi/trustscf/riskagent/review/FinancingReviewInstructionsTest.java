package io.github.yitingzhiqi.trustscf.riskagent.review;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class FinancingReviewInstructionsTest {

    @Test
    void passesTheReceivableIdAndTreatsMissingPaymentsAccordingToDueStatus() {
        assertThat(FinancingReviewService.INSTRUCTIONS)
                .containsPattern("本次应收账款.*receivableId.*getLatestReconciliation")
                .containsPattern("MISSING_PAYMENT.*paymentDue.*NOT_YET_DUE.*正常状态.*不算风险.*MANUAL_REVIEW")
                .contains("OVERDUE 视为风险", "UNKNOWN 按事实不足处理");
    }
}
