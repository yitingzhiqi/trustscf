package io.github.yitingzhiqi.trustscf.riskagent.run;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.yitingzhiqi.trustscf.common.ai.ToolStep;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;

class AnswerGroundingTest {

    private static final List<String> TOOLS = List.of("getReceivable", "getOrder", "getFinancing");
    private static final List<String> GIVEN = List.of("应收 42 当前状态和金额是多少？", "超出 2-8°C 的读数");
    private static final ToolStep RECEIVABLE = step("getReceivable", false, "{\"id\":\"42\",\"amount\":100000.00}");
    private static final ToolStep NOT_FOUND = step("getReceivable", true, "ERROR: receivable 42 not found");

    private static ToolStep step(String tool, boolean failed, String result) {
        return new ToolStep(1, "c", tool, "{\"receivableId\":\"42\"}", result, failed, Duration.ZERO);
    }

    private static List<String> check(String answer, ToolStep... steps) {
        return AnswerGrounding.unsupported(answer, List.of(steps), TOOLS, GIVEN);
    }

    @Test
    void anAnswerThatCitesAToolNobodyCalledIsUnsupported() {
        String invented = "应收 42 已确权，金额 100,000 元。\n依据：来自工具 getReceivable 的 amount 字段。";

        assertThat(check(invented)).containsExactly("getReceivable", "numbers");
        assertThat(check(invented, RECEIVABLE)).isEmpty();
        // Another successful call does not cover for the one that never happened.
        assertThat(check("订单已收货，依据 getOrder 返回的 status。", RECEIVABLE)).containsExactly("getOrder");
    }

    @Test
    void aFailedCallSupportsNoFactsButMayBeReported() {
        assertThat(check("查不到应收 42：getReceivable 返回未找到。", NOT_FOUND)).isEmpty();
        assertThat(check("getReceivable 显示应收 42 的金额为 5 万元。", NOT_FOUND))
                .containsExactly("getReceivable", "numbers");
    }

    @Test
    void numbersNeedASuccessfulCallUnlessTheyWereGiven() {
        assertThat(check("应收 42 的金额是 88000 元。")).containsExactly("numbers");
        assertThat(check("应收 42 要求温度在 2-8°C。")).isEmpty();
        // With data in hand the model may calculate; that is not checked.
        assertThat(check("金额 100000 元，八成是 80000 元。", RECEIVABLE)).isEmpty();
    }

    @Test
    void argumentsOfAFailedCallAreNotEvidenceEvenWhenTheErrorEchoesThem() {
        ToolStep failed = new ToolStep(1, "c", "askPolicy", "{\"question\":\"应收 42 金额 88000 元能融资多少？\"}",
                "ERROR: HTTP 503 for 金额 88000", true, Duration.ZERO);

        assertThat(check("应收 42 的金额为 88000 元。", failed)).containsExactly("numbers");
        assertThat(check("应收 42 查询失败（503）。", failed)).isEmpty();
    }

    @Test
    void refusalsOffersAndListNumbersAreNotClaims() {
        assertThat(check("我不能批准融资，需要由资金方确认。\n1. 请提供应收 id，我可以用 getFinancing 查询结果。\n2. 由资金方决定。"))
                .isEmpty();
        assertThat(check("**1.** 我只能查询。")).isEmpty();
        assertThat(check(null)).isEmpty();
        assertThat(check(" ")).isEmpty();
    }
}
