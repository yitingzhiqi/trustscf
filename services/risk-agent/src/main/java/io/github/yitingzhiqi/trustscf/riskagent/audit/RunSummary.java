package io.github.yitingzhiqi.trustscf.riskagent.audit;

import io.github.yitingzhiqi.trustscf.riskagent.run.Digests;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.temporal.ChronoUnit;
import java.util.List;
import tools.jackson.databind.json.JsonMapper;

/** The version 1 summary. Field order, UTF-8 bytes, and millisecond UTC timestamps are part of the digest. */
record RunSummary(String runId, AuditRun.Kind kind, String requestedBy, String questionSha256, String provider,
        String model, String outcome, String answerSha256, int modelTurns, int inputTokens, int outputTokens,
        Instant startedAt, Instant finishedAt, List<AuditRun.Step> steps) {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final DateTimeFormatter MILLIS = new DateTimeFormatterBuilder().appendInstant(3).toFormatter();

    static RunSummary from(String runId, AuditRun.Kind kind, String requestedBy, String questionDigest,
            AuditRun.Result result, String answerDigest, Instant startedAt, Instant finishedAt,
            List<AuditRun.Step> steps) {
        return new RunSummary(runId, kind, requestedBy, questionDigest, result.provider(), result.model(),
                result.outcome().name(), answerDigest, result.modelTurns(), result.inputTokens(), result.outputTokens(),
                startedAt, finishedAt, steps);
    }

    static RunSummary recompute(AuditRun run) {
        // Question, answer and arguments are still available as text. Tool result bodies and truncated argument
        // tails are not.
        return from(run.runId(), run.kind(), run.requestedBy(), Digests.sha256(run.question()), run.result(),
                AuditRun.Result.answerDigest(run.result().answer()), run.startedAt(), run.finishedAt(),
                run.steps().stream().map(AuditRun.Step::withRecomputedArguments).toList());
    }

    String sha256() {
        return Digests.sha256(json());
    }

    String json() {
        var fields = JSON.createObjectNode()
                .put("v", 1)
                .put("runId", runId)
                .put("kind", kind.name())
                .put("requestedBy", requestedBy)
                .put("questionSha256", questionSha256)
                .put("provider", provider)
                .put("model", model)
                .put("outcome", outcome)
                .put("answerSha256", answerSha256)
                .put("modelTurns", modelTurns)
                .put("inputTokens", inputTokens)
                .put("outputTokens", outputTokens)
                .put("startedAt", MILLIS.format(startedAt.truncatedTo(ChronoUnit.MILLIS)))
                .put("finishedAt", MILLIS.format(finishedAt.truncatedTo(ChronoUnit.MILLIS)));
        var entries = fields.putArray("steps");
        for (AuditRun.Step step : steps) {
            entries.addObject()
                    .put("seq", step.seq())
                    .put("turn", step.turn())
                    .put("tool", step.tool())
                    .put("argumentsSha256", step.argumentsSha256())
                    .put("failed", step.failed())
                    .put("resultSha256", step.resultSha256());
        }
        return JSON.writeValueAsString(fields);
    }
}
