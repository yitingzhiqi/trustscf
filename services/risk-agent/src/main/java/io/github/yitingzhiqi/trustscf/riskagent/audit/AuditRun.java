package io.github.yitingzhiqi.trustscf.riskagent.audit;

import io.github.yitingzhiqi.trustscf.common.ai.ToolChatResult;
import io.github.yitingzhiqi.trustscf.common.ai.ToolStep;
import io.github.yitingzhiqi.trustscf.riskagent.guard.PromptInjectionGuard;
import io.github.yitingzhiqi.trustscf.riskagent.run.Digests;
import java.time.Instant;
import java.util.List;
import java.util.stream.IntStream;

/** The stored run and the safe-to-return subset of its tool trace. */
public record AuditRun(String runId, Kind kind, String requestedBy, String question, String questionSha256,
        Status status, int attempts, Instant startedAt, Instant finishedAt, Result result, List<Step> steps,
        String summarySha256, AnchorStatus anchorStatus) {

    public enum Kind { QUESTION, FINANCING_REVIEW }

    public enum Status { RUNNING, COMPLETED, FAILED }

    public enum AnchorStatus { PENDING, SUBMITTED, REJECTED }

    public AuditRun {
        steps = List.copyOf(steps);
    }

    public static AuditRun running(String runId, Kind kind, String requestedBy, String question, int attempts,
            Instant startedAt) {
        return new AuditRun(runId, kind, requestedBy, question, Digests.sha256(question), Status.RUNNING, attempts,
                startedAt, null, null, List.of(), null, null);
    }

    public AuditRun completed(ToolChatResult trace, Instant finished) {
        Result finishedResult = Result.from(trace);
        List<Step> finishedSteps = IntStream.range(0, trace.steps().size())
                .mapToObj(i -> Step.from(i + 1, trace.steps().get(i))).toList();
        String digest = RunSummary.from(runId, kind, requestedBy, questionSha256, finishedResult,
                finishedResult.answerSha256(), startedAt, finished, finishedSteps).sha256();
        return new AuditRun(runId, kind, requestedBy, question, questionSha256, Status.COMPLETED, attempts,
                startedAt, finished, finishedResult, finishedSteps, digest, AnchorStatus.PENDING);
    }

    public record Result(ToolChatResult.Outcome outcome, String answer, String answerSha256, String provider,
            String model, int modelTurns, int inputTokens, int outputTokens, long latencyMs) {

        private static Result from(ToolChatResult value) {
            return new Result(value.outcome(), value.text(), answerDigest(value.text()), value.provider().name(),
                    value.model(), value.modelTurns(), value.usage().inputTokens(), value.usage().outputTokens(),
                    value.latency().toMillis());
        }

        static String answerDigest(String answer) {
            return answer == null ? null : Digests.sha256(answer);
        }
    }

    public record Step(int seq, int turn, String callId, String tool, String arguments, boolean argumentsTruncated,
            String argumentsSha256, boolean failed, String resultSha256, int resultChars, long latencyMs,
            List<String> injectionSignals) {

        public Step {
            injectionSignals = injectionSignals == null ? List.of() : List.copyOf(injectionSignals);
        }

        private static final int ARGUMENT_LIMIT = 4000;

        /** Digests the stored arguments again; only a text cut at the limit has to rely on the stored digest. */
        Step withRecomputedArguments() {
            boolean tailLost = argumentsTruncated && arguments.codePointCount(0, arguments.length()) == ARGUMENT_LIMIT;
            return tailLost ? this : new Step(seq, turn, callId, tool, arguments, argumentsTruncated,
                    Digests.sha256(arguments), failed, resultSha256, resultChars, latencyMs, injectionSignals);
        }

        private static Step from(int seq, ToolStep step) {
            String full = step.arguments();
            boolean truncated = full.codePointCount(0, full.length()) > ARGUMENT_LIMIT;
            String arguments = truncated ? full.substring(0, full.offsetByCodePoints(0, ARGUMENT_LIMIT)) : full;
            return new Step(seq, step.turn(), step.callId(), step.tool(), arguments, truncated, Digests.sha256(full),
                    step.failed(), Digests.sha256(step.result()), step.result().length(), step.latency().toMillis(),
                    PromptInjectionGuard.signalsIn(step.result()));
        }
    }
}
