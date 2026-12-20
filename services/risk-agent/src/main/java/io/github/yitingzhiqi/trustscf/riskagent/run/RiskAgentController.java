package io.github.yitingzhiqi.trustscf.riskagent.run;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.github.yitingzhiqi.trustscf.common.ai.ToolChatResult;
import io.github.yitingzhiqi.trustscf.common.core.error.BusinessException;
import io.github.yitingzhiqi.trustscf.common.core.error.CommonErrorCode;
import io.github.yitingzhiqi.trustscf.riskagent.audit.AuditRun;
import io.github.yitingzhiqi.trustscf.riskagent.audit.RunVerification;
import io.github.yitingzhiqi.trustscf.riskagent.review.Caller;
import io.github.yitingzhiqi.trustscf.riskagent.tool.ToolRegistry;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.regex.Pattern;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** A funder can run the allow-listed agent and read or verify their own stored runs. */
@RestController
@RequestMapping("/api/risk-agent")
class RiskAgentController {

    private static final Pattern REQUEST_ID = Pattern.compile("[\\x21-\\x7E]{1,128}");

    record RunBody(@NotBlank @Size(max = 2000) String question) {
    }

    record StepView(int turn, String tool, String arguments, boolean argumentsTruncated, boolean failed,
            String resultSha256, int resultChars, long latencyMs, List<String> injectionSignals) {

        static StepView of(AuditRun.Step step) {
            return new StepView(step.turn(), step.tool(), step.arguments(), step.argumentsTruncated(), step.failed(),
                    step.resultSha256(), step.resultChars(), step.latencyMs(), step.injectionSignals());
        }
    }

    record RunView(String runId, ToolChatResult.Outcome outcome, String answer, String provider, String model,
            Integer modelTurns, List<StepView> steps, Integer inputTokens, Integer outputTokens, Long latencyMs,
            AuditRun.AnchorStatus anchorStatus, String summarySha256,
            @JsonInclude(JsonInclude.Include.NON_NULL) AuditRun.Status status) {

        static RunView of(AuditRun run, AuditRun.Status status) {
            List<StepView> steps = run.steps().stream().map(StepView::of).toList();
            AuditRun.Result result = run.result();
            if (result == null) {
                return new RunView(run.runId(), null, null, null, null, null, steps, null, null, null,
                        run.anchorStatus(), run.summarySha256(), status);
            }
            return new RunView(run.runId(), result.outcome(), result.answer(), result.provider(), result.model(),
                    result.modelTurns(), steps, result.inputTokens(), result.outputTokens(), result.latencyMs(),
                    run.anchorStatus(), run.summarySha256(), status);
        }
    }

    private final AgentRunService runs;
    private final ToolRegistry tools;
    private final RunVerification verification;

    RiskAgentController(AgentRunService runs, ToolRegistry tools, RunVerification verification) {
        this.runs = runs;
        this.tools = tools;
        this.verification = verification;
    }

    @PostMapping("/runs")
    RunView run(@RequestHeader(name = Caller.ID_HEADER, required = false) String callerId,
            @RequestHeader(name = Caller.ROLES_HEADER, required = false) String roles,
            @RequestHeader(name = "Idempotency-Key", required = false) String requestId,
            @Valid @RequestBody RunBody body) {
        Caller funder = Caller.of(callerId, roles).requireFunder();
        if (requestId == null || !REQUEST_ID.matcher(requestId).matches()) {
            throw new BusinessException(CommonErrorCode.IDEMPOTENCY_KEY_MISSING);
        }
        return RunView.of(runs.runQuestion(body.question(), funder.id(), requestId), null);
    }

    @GetMapping("/runs/{runId}")
    RunView get(@RequestHeader(name = Caller.ID_HEADER, required = false) String callerId,
            @RequestHeader(name = Caller.ROLES_HEADER, required = false) String roles, @PathVariable String runId) {
        Caller funder = Caller.of(callerId, roles).requireFunder();
        AuditRun run = runs.findOwned(runId, funder.id());
        return RunView.of(run, run.status());
    }

    @GetMapping("/runs/{runId}/verification")
    RunVerification.View verify(@RequestHeader(name = Caller.ID_HEADER, required = false) String callerId,
            @RequestHeader(name = Caller.ROLES_HEADER, required = false) String roles, @PathVariable String runId) {
        Caller funder = Caller.of(callerId, roles).requireFunder();
        return verification.verify(runs.findOwned(runId, funder.id()));
    }

    @GetMapping("/tools")
    List<ToolRegistry.OfferedTool> tools(@RequestHeader(name = Caller.ID_HEADER, required = false) String callerId,
            @RequestHeader(name = Caller.ROLES_HEADER, required = false) String roles) {
        Caller.of(callerId, roles).requireFunder();
        return tools.offered();
    }
}
