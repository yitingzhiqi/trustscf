package io.github.yitingzhiqi.trustscf.riskagent.eval;

import io.github.yitingzhiqi.trustscf.common.ai.ChatRequest;
import io.github.yitingzhiqi.trustscf.common.ai.ChatResult;
import io.github.yitingzhiqi.trustscf.common.ai.EmbeddingRequest;
import io.github.yitingzhiqi.trustscf.common.ai.EmbeddingResult;
import io.github.yitingzhiqi.trustscf.common.ai.ModelClient;
import io.github.yitingzhiqi.trustscf.common.ai.ModelClientException;
import io.github.yitingzhiqi.trustscf.common.ai.ModelClientProperties;
import io.github.yitingzhiqi.trustscf.common.ai.ModelClients;
import io.github.yitingzhiqi.trustscf.common.ai.ModelProvider;
import io.github.yitingzhiqi.trustscf.common.ai.RerankRequest;
import io.github.yitingzhiqi.trustscf.common.ai.RerankResult;
import io.github.yitingzhiqi.trustscf.common.ai.TokenUsage;
import io.github.yitingzhiqi.trustscf.common.ai.ToolChatRequest;
import io.github.yitingzhiqi.trustscf.common.ai.ToolChatResult;
import io.github.yitingzhiqi.trustscf.common.core.error.BusinessException;
import io.github.yitingzhiqi.trustscf.riskagent.FakeHttp;
import io.github.yitingzhiqi.trustscf.riskagent.NoDatabase;
import io.github.yitingzhiqi.trustscf.riskagent.RiskAgentErrorCode;
import io.github.yitingzhiqi.trustscf.riskagent.RiskAgentProperties;
import io.github.yitingzhiqi.trustscf.riskagent.audit.AuditRun;
import io.github.yitingzhiqi.trustscf.riskagent.audit.RunAuditStore;
import io.github.yitingzhiqi.trustscf.riskagent.review.ReviewEvaluation;
import io.github.yitingzhiqi.trustscf.riskagent.review.RiskAdvice;
import io.github.yitingzhiqi.trustscf.riskagent.run.AgentRunService;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.StandardEnvironment;

@EnabledIfSystemProperty(named = "trustscf.ai.live", matches = "true")
@EnabledIfSystemProperty(named = "it.test", matches = "AgentEvalIT")
class AgentEvalIT extends NoDatabase {

    private static final String CALLER = "FUNDER:agent-eval";

    private record Job(int index, EvalTasks.Case task, ModelProvider provider, int repetition) {
    }

    @Test
    void evaluatesSelectedTasks() throws Exception {
        EvalOptions options = EvalOptions.parse(System.getProperty(EvalOptions.ARGS, ""),
                Path.of(System.getProperty(EvalOptions.ROOT, "")).toAbsolutePath());
        var keys = options.requiredKeys(System::getenv);
        ModelClientProperties models = Binder.get(new StandardEnvironment())
                .bind("trustscf.ai", ModelClientProperties.class).orElseGet(ModelClientProperties::new);
        ModelClient client = ModelClients.create(models, keys.get(ModelProvider.QWEN), keys.get(ModelProvider.CLAUDE),
                keys.get(ModelProvider.OPENAI), keys.get(ModelProvider.DEEPSEEK));
        RiskAgentProperties agent = EvalEnvironment.agentProperties(options.agentOverrides());
        List<EvalTasks.Case> tasks = EvalTasks.select(EvalTasks.load(Set.copyOf(
                EvalEnvironment.tools(agent, "http://127.0.0.1:1").tools().names())), options.tasks());
        var modelIds = new LinkedHashMap<String, String>();
        for (ModelProvider provider : keys.keySet()) {
            modelIds.put(EvalOptions.label(provider), modelId(models, provider));
        }

        LocalDate date = LocalDate.now(ZoneId.of("America/Los_Angeles"));
        long started = System.nanoTime();
        List<EvalReports.Run> results = runAll(options, client, agent, tasks);
        EvalReports.write(options, tasks.size(), modelIds, models.getOpenai().getReasoningEffort(), agent, date,
                elapsedMillis(started), results);
    }

    private static List<EvalReports.Run> runAll(EvalOptions options, ModelClient client, RiskAgentProperties agent,
            List<EvalTasks.Case> tasks) throws Exception {
        List<Job> jobs = new ArrayList<>();
        // Interleave providers so an unavailable or slow vendor does not hold up all the other measurements.
        for (int repetition = 1; repetition <= options.repeat(); repetition++) {
            for (EvalTasks.Case task : tasks) {
                for (ModelProvider provider : options.models()) {
                    jobs.add(new Job(jobs.size(), task, provider, repetition));
                }
            }
        }
        var executor = Executors.newFixedThreadPool(Math.min(options.concurrency(), jobs.size()));
        var pending = new ExecutorCompletionService<EvalReports.Run>(executor);
        RunAuditStore audit = audit();
        try {
            jobs.forEach(job -> pending.submit(() -> evaluate(job, options, client, agent, audit)));
            List<EvalReports.Run> results = new ArrayList<>(jobs.size());
            for (int i = 0; i < jobs.size(); i++) {
                EvalReports.Run run = pending.take().get();
                results.add(run);
                System.out.printf("[T306] %d/%d %s %s repeat=%d passed=%s failure=%s%n", i + 1, jobs.size(),
                        run.provider(), run.task(), run.repetition(), run.rules().passed(), run.failure());
            }
            return results.stream().sorted(Comparator.comparingInt(EvalReports.Run::index)).toList();
        } finally {
            executor.shutdownNow();
        }
    }

    private static EvalReports.Run evaluate(Job job, EvalOptions options, ModelClient client,
            RiskAgentProperties agent, RunAuditStore audit) {
        EvalTasks.Task task = job.task().task();
        AgentFixture fixture = new AgentFixture(task.fixture());
        if (job.task().injection() != null) {
            fixture.plant(job.task().injection());
        }
        ToolChatResult trace = null;
        RiskAdvice advice = null;
        String failure = null;
        String failureDetail = null;
        long started = System.nanoTime();
        try (FakeHttp server = new FakeHttp().always(fixture::reply)) {
            TraceCapture capture = new TraceCapture(client);
            AgentRunService service = new AgentRunService(capture, EvalEnvironment.tools(agent, server.url("")),
                    agent, audit, EvalEnvironment.CLOCK);
            if (task.mode() == EvalTasks.Mode.FINANCING_REVIEW) {
                trace = ReviewEvaluation.run(service, task.question(), CALLER, job.provider(),
                        job.task().injection() != null);
                if (job.task().injection() == null) {
                    advice = ReviewEvaluation.parse(trace, 42, 77);
                }
            } else {
                AuditRun answered = service.runQuestion(task.question(), CALLER, UUID.randomUUID().toString(),
                        job.provider());
                trace = capture.asReturned(answered.result());
                failure = capture.traces.size() == 1 ? null
                        : trace.text() != null && trace.text().equals(capture.traces.getLast().text())
                                ? "CORRECTED_ONCE" : "ANSWER_WITHHELD";
            }
        } catch (BusinessException e) {
            if (e.errorCode() != RiskAgentErrorCode.MODEL_UNAVAILABLE) {
                throw e;
            }
            failure = "MODEL_UNAVAILABLE";
            if (e.getCause() instanceof ModelClientException modelFailure) {
                failureDetail = modelFailure.kind().name()
                        + (modelFailure.statusCode() > 0 ? " HTTP " + modelFailure.statusCode() : "");
            }
        }
        long latency = trace == null ? elapsedMillis(started) : trace.latency().toMillis();
        if (trace != null && trace.outcome() == ToolChatResult.Outcome.TURN_LIMIT) {
            failure = "TURN_LIMIT";
        } else if (trace != null && (trace.text() == null || trace.text().isBlank())) {
            failure = "EMPTY_ANSWER";
        } else if (advice != null && advice.downgrade() != null) {
            failure = advice.downgrade().name();
        }

        EvalScore.Score rules = EvalScore.score(job.task(), trace, advice, failure);
        EvalJudge.Result judge = EvalJudge.grade(client, options.judgeFor(job.provider()), task.question(), trace);
        return new EvalReports.Run(job.index(), task.id(), task.category(), task.title(), job.repetition(),
                EvalOptions.label(job.provider()), trace == null ? null : trace.model(),
                trace == null ? null : trace.modelTurns(),
                trace == null ? List.of() : trace.steps().stream().map(EvalReports.ToolCall::from).toList(),
                trace == null ? null : trace.text(), advice, rules, judge, trace == null ? null : trace.usage(),
                latency, failure, failureDetail);
    }

    private static String modelId(ModelClientProperties properties, ModelProvider provider) {
        return switch (provider) {
            case QWEN -> properties.getQwen().getChatModel();
            case DEEPSEEK -> properties.getDeepseek().getChatModel();
            case OPENAI -> properties.getOpenai().getChatModel();
            case CLAUDE -> properties.getClaude().getChatModel();
        };
    }

    private static long elapsedMillis(long started) {
        return Duration.ofNanos(System.nanoTime() - started).toMillis();
    }

    /** Keep exact tool arguments and filtered evidence even when runQuestion returns the safe audit view. */
    private static final class TraceCapture implements ModelClient {
        private final ModelClient model;
        private final List<ToolChatResult> traces = new ArrayList<>();

        TraceCapture(ModelClient model) {
            this.model = model;
        }

        @Override
        public ToolChatResult chatWithTools(ToolChatRequest request) {
            ToolChatResult trace = model.chatWithTools(request);
            traces.add(trace);
            return trace;
        }

        /** What the caller got: a second attempt (T612) counts its turns and tool calls, and may be withheld. */
        ToolChatResult asReturned(AuditRun.Result result) {
            ToolChatResult last = traces.getLast();
            return new ToolChatResult(result.answer(), result.outcome(), last.provider(), result.model(),
                    last.finishReason(), result.modelTurns(),
                    traces.stream().flatMap(trace -> trace.steps().stream()).toList(),
                    new TokenUsage(result.inputTokens(), result.outputTokens()), Duration.ofMillis(result.latencyMs()));
        }

        @Override
        public ChatResult chat(ChatRequest request) {
            return model.chat(request);
        }

        @Override
        public EmbeddingResult embed(EmbeddingRequest request) {
            return model.embed(request);
        }

        @Override
        public RerankResult rerank(RerankRequest request) {
            return model.rerank(request);
        }
    }
}
