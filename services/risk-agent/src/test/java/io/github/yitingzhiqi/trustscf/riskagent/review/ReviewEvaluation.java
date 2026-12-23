package io.github.yitingzhiqi.trustscf.riskagent.review;

import io.github.yitingzhiqi.trustscf.common.ai.ModelProvider;
import io.github.yitingzhiqi.trustscf.common.ai.ToolChatResult;
import io.github.yitingzhiqi.trustscf.riskagent.run.AgentRunService;

/** Test-side access to the same review instructions and advice parser used by the production service. */
public final class ReviewEvaluation {

    private ReviewEvaluation() {
    }

    public static ToolChatResult run(AgentRunService service, String question, String caller,
            ModelProvider provider, boolean injection) {
        // T305's injection regression uses the financing prompt without the structured proposal instructions.
        String instructions = injection ? null : FinancingReviewService.INSTRUCTIONS;
        return service.runFinancingReview(question, instructions, caller, provider).result();
    }

    public static RiskAdvice parse(ToolChatResult trace, long receivableId, long financingId) {
        return AdviceParser.parse(trace, receivableId, financingId);
    }
}
