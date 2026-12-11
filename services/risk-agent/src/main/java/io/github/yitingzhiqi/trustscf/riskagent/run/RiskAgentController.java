package io.github.yitingzhiqi.trustscf.riskagent.run;

import io.github.yitingzhiqi.trustscf.common.ai.ToolChatResult;
import io.github.yitingzhiqi.trustscf.common.ai.ToolStep;
import io.github.yitingzhiqi.trustscf.riskagent.review.Caller;
import io.github.yitingzhiqi.trustscf.riskagent.tool.ToolRegistry;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * {@code POST /api/risk-agent/runs} runs the agent on one question; {@code GET /api/risk-agent/tools} lists
 * what the model is offered. Both are for a {@code FUNDER} only (gateway headers): the agent reads every party's
 * records as {@code RISK_AGENT}, so other callers would get around scf-core's own access rules (T303 review). The run answer lists every tool call with its arguments, outcome and a hash of
 * the result, not the result itself (the caller can look the data up through the owning service).
 */
@RestController
@RequestMapping("/api/risk-agent")
class RiskAgentController {

    record RunBody(@NotBlank @Size(max = 2000) String question) {
    }

    record StepView(int turn, String tool, String arguments, boolean failed, String resultSha256, int resultChars,
            long latencyMs) {

        static StepView of(ToolStep s) {
            return new StepView(s.turn(), s.tool(), s.arguments(), s.failed(), Digests.sha256(s.result()),
                    s.result().length(), s.latency().toMillis());
        }
    }

    record RunView(String runId, ToolChatResult.Outcome outcome, String answer, String provider, String model,
            int modelTurns, List<StepView> steps, int inputTokens, int outputTokens, long latencyMs) {
    }

    private final AgentRunService runs;
    private final ToolRegistry tools;

    RiskAgentController(AgentRunService runs, ToolRegistry tools) {
        this.runs = runs;
        this.tools = tools;
    }

    @PostMapping("/runs")
    RunView run(@RequestHeader(name = Caller.ID_HEADER, required = false) String callerId,
            @RequestHeader(name = Caller.ROLES_HEADER, required = false) String roles,
            @Valid @RequestBody RunBody body) {
        Caller.of(callerId, roles).requireFunder();
        AgentRunService.AgentRun run = runs.run(body.question().trim());
        ToolChatResult r = run.result();
        return new RunView(run.runId(), r.outcome(), r.text(), r.provider().name(), r.model(), r.modelTurns(),
                r.steps().stream().map(StepView::of).toList(), r.usage().inputTokens(), r.usage().outputTokens(),
                r.latency().toMillis());
    }

    @GetMapping("/tools")
    List<ToolRegistry.OfferedTool> tools(@RequestHeader(name = Caller.ID_HEADER, required = false) String callerId,
            @RequestHeader(name = Caller.ROLES_HEADER, required = false) String roles) {
        Caller.of(callerId, roles).requireFunder();
        return tools.offered();
    }
}
