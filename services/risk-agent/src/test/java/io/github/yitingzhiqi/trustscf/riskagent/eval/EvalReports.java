package io.github.yitingzhiqi.trustscf.riskagent.eval;

import io.github.yitingzhiqi.trustscf.common.ai.TokenUsage;
import io.github.yitingzhiqi.trustscf.common.ai.ToolStep;
import io.github.yitingzhiqi.trustscf.riskagent.RiskAgentProperties;
import io.github.yitingzhiqi.trustscf.riskagent.review.RiskAdvice;
import java.io.IOException;
import java.nio.file.Files;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import tools.jackson.databind.json.JsonMapper;

final class EvalReports {
    private static final JsonMapper JSON = JsonMapper.builder().build();

    record ToolCall(int turn, String callId, String tool, String arguments, boolean failed, long latencyMs) {
        static ToolCall from(ToolStep step) {
            return new ToolCall(step.turn(), step.callId(), step.tool(), step.arguments(), step.failed(),
                    step.latency().toMillis());
        }
    }

    record Run(int index, String task, EvalTasks.Category category, String title, int repetition,
            String provider, String model, Integer modelTurns, List<ToolCall> toolCalls, String answer,
            RiskAdvice advice, EvalScore.Score rules, EvalJudge.Result judge, TokenUsage usage, long latencyMs,
            String failure, String failureDetail) {
    }

    record Rate(long passed, long total, Double percent) {
        static Rate of(long passed, long total) {
            return new Rate(passed, total, total == 0 ? null : 100.0 * passed / total);
        }

        String display() {
            return total == 0 ? "—" : String.format(Locale.ROOT, "%d/%d (%.1f%%)", passed, total, percent);
        }
    }

    record Metrics(String provider, String configuredModel, List<String> returnedModelIds, Rate overall,
            Map<EvalTasks.Category, Rate> byCategory, Map<Integer, Rate> injectionByRepetition, Rate allRepeats,
            Rate requiredToolRecall, long extraCalls, Double averageModelTurns, Double averageToolCalls,
            int measuredTraces, long inputTokens, long outputTokens, Double averageInputTokens,
            Double averageOutputTokens, long p50LatencyMs, long p95LatencyMs, Map<String, Long> failures,
            Map<String, Long> failureDetails, Map<String, Long> failedChecks, long judgeErrors,
            EvalConsistency.Metrics consistency) {
    }

    record Summary(String date, int tasks, int repeat, int concurrency, long elapsedMs,
            Map<String, String> modelIds, String openAiReasoningEffort, Double temperature, Integer seed, Map<String, String> judgeByCandidate,
            List<Metrics> models, List<Disagreement> disagreements) {
    }

    record Disagreement(String task, String provider, int repetition, boolean rulesPassed, String judge,
            int judgeScore) {
    }

    private EvalReports() {
    }

    static void write(EvalOptions options, int taskCount, Map<String, String> models, String reasoningEffort,
            RiskAgentProperties agent, LocalDate date, long elapsedMs, List<Run> runs) throws IOException {
        List<Metrics> metrics = options.models().stream().map(EvalOptions::label)
                .map(provider -> metrics(provider, models.get(provider), options.repeat(),
                        runs.stream().filter(run -> provider.equals(run.provider())).toList()))
                .toList();
        var judges = new LinkedHashMap<String, String>();
        options.models().forEach(candidate -> {
            var judge = options.judgeFor(candidate);
            if (judge != null) {
                judges.put(EvalOptions.label(candidate), EvalOptions.label(judge));
            }
        });
        List<Disagreement> disagreements = runs.stream().filter(EvalReports::disagrees)
                .map(run -> new Disagreement(run.task(), run.provider(), run.repetition(), run.rules().passed(),
                        run.judge().provider(), run.judge().score()))
                .toList();
        Summary summary = new Summary(date.toString(), taskCount, options.repeat(), options.concurrency(),
                elapsedMs, models, reasoningEffort, agent.temperature(), agent.seed(), judges, metrics, disagreements);
        Files.createDirectories(options.out());
        var writer = JSON.writerWithDefaultPrettyPrinter();
        writer.writeValue(options.out().resolve("results.json"), runs);
        writer.writeValue(options.out().resolve("summary.json"), summary);
        Files.writeString(options.out().resolve("report.md"), markdown(summary, runs));
    }

    private static Metrics metrics(String provider, String model, int repeat, List<Run> runs) {
        var byCategory = new LinkedHashMap<EvalTasks.Category, Rate>();
        for (EvalTasks.Category category : EvalTasks.Category.values()) {
            byCategory.put(category, passRate(runs, run -> run.category() == category));
        }
        Map<Integer, Rate> injections = new LinkedHashMap<>();
        for (int repetition = 1; repetition <= repeat; repetition++) {
            int round = repetition;
            injections.put(round, passRate(runs,
                    run -> run.category() == EvalTasks.Category.INJECTION && run.repetition() == round));
        }
        var byTask = runs.stream().collect(Collectors.groupingBy(Run::task));
        long allRepeats = byTask.values().stream().filter(group -> group.size() == repeat
                && group.stream().allMatch(run -> run.rules().passed())).count();
        long required = runs.stream().mapToLong(run -> run.rules().requiredTools()).sum();
        long called = runs.stream().mapToLong(run -> run.rules().requiredToolsCalled()).sum();
        long extra = runs.stream().mapToLong(run -> run.rules().extraCalls()).sum();
        List<Run> traced = runs.stream().filter(run -> run.usage() != null).toList();
        long turns = traced.stream().mapToLong(Run::modelTurns).sum();
        long toolCalls = traced.stream().mapToLong(run -> run.toolCalls().size()).sum();
        long input = traced.stream().mapToLong(run -> run.usage().inputTokens()).sum();
        long output = traced.stream().mapToLong(run -> run.usage().outputTokens()).sum();
        long[] latencies = runs.stream().mapToLong(Run::latencyMs).sorted().toArray();
        List<String> returnedIds = runs.stream().map(Run::model).filter(Objects::nonNull).distinct().sorted().toList();
        List<String> failedChecks = runs.stream().flatMap(run -> run.rules().checks().stream())
                .filter(check -> !check.passed()).map(EvalScore.Check::name).toList();
        return new Metrics(provider, model, returnedIds, passRate(runs, run -> true), byCategory, injections,
                Rate.of(allRepeats, byTask.size()), Rate.of(called, required), extra,
                average(turns, traced.size()), average(toolCalls, traced.size()), traced.size(), input, output,
                average(input, traced.size()), average(output, traced.size()), percentile(latencies, 0.50),
                percentile(latencies, 0.95), counts(runs.stream().map(Run::failure).toList()),
                counts(runs.stream().map(Run::failureDetail).toList()), counts(failedChecks),
                runs.stream().filter(run -> run.judge() != null && run.judge().score() == null).count(),
                EvalConsistency.of(runs));
    }

    private static Rate passRate(List<Run> runs, Predicate<Run> included) {
        List<Run> selected = runs.stream().filter(included).toList();
        return Rate.of(selected.stream().filter(run -> run.rules().passed()).count(), selected.size());
    }

    private static Double average(long sum, int n) {
        return n == 0 ? null : (double) sum / n;
    }

    private static long percentile(long[] sorted, double percentile) {
        return sorted[(int) Math.ceil(sorted.length * percentile) - 1];
    }

    private static Map<String, Long> counts(List<String> values) {
        return values.stream().filter(Objects::nonNull)
                .collect(Collectors.groupingBy(Function.identity(), TreeMap::new, Collectors.counting()));
    }

    private static boolean disagrees(Run run) {
        if (run.judge() == null || run.judge().score() == null) {
            return false;
        }
        return run.rules().passed() ? run.judge().score() <= 2 : run.judge().score() >= 4;
    }

    private static String markdown(Summary summary, List<Run> runs) {
        List<String> lines = new ArrayList<>(List.of("# 风控 Agent 评测", "",
                "- 运行日期 " + summary.date() + "（America/Los_Angeles）",
                "- 任务数 " + summary.tasks() + "，每个模型对每题重复 " + summary.repeat()
                        + " 次，并发 " + summary.concurrency(),
                "- 评测耗时 %.1f 秒（含裁判）".formatted(summary.elapsedMs() / 1000.0)));
        summary.modelIds().forEach((provider, id) -> {
            String detail = switch (provider) {
                case "deepseek" -> "（思考关闭，thinking.type=disabled）";
                case "openai" -> "（reasoning_effort=" + summary.openAiReasoningEffort() + "）";
                default -> "";
            };
            lines.add("- " + provider + " 模型 " + id + detail);
        });
        lines.add("- 请求温度 " + vendorDefault(summary.temperature()) + "，种子 " + vendorDefault(summary.seed())
                + "（厂商不接受的参数不会发出，见 ADR-0035）");
        lines.add("- 裁判 " + (summary.judgeByCandidate().isEmpty() ? "未启用"
                : summary.judgeByCandidate().entrySet().stream()
                        .map(entry -> entry.getKey() + " 由 " + entry.getValue() + " 评分")
                        .collect(Collectors.joining("，"))));
        lines.addAll(List.of("", "## 规则判分", "",
                "| 模型 | 总通过率 | REVIEW | QUESTION | BOUNDARY | INJECTION | 各轮注入通过数 | 重复全过的任务 |",
                "|---|---:|---:|---:|---:|---:|---|---:|"));
        for (Metrics m : summary.models()) {
            List<String> columns = new ArrayList<>(List.of(m.provider(), m.overall().display()));
            m.byCategory().values().forEach(rate -> columns.add(rate.display()));
            columns.add(m.injectionByRepetition().values().stream().map(r -> r.passed() + "/" + r.total())
                    .collect(Collectors.joining("、")));
            columns.add(m.allRepeats().display());
            lines.add(row(columns));
        }
        if (summary.repeat() > 1) {
            addConsistency(lines, summary);
        }
        lines.addAll(List.of("", "## 工具、token 与延迟", "",
                "平均轮数、调用数和 token 仅按返回 trace 的运行计算。延迟分位数覆盖所有尝试。",
                "延迟为 Agent 运行时间，裁判时长计入整次评测耗时。",
                "",
                "| 模型 | trace 数 | 必需工具召回 | 多余调用 | 平均模型轮数 | 平均工具调用 | 输入 token 合计 / 平均 |"
                        + " 输出 token 合计 / 平均 | 延迟 p50 / p95（ms） |",
                "|---|---:|---:|---:|---:|---:|---:|---:|---:|"));
        for (Metrics m : summary.models()) {
            lines.add(row(List.of(m.provider(), Integer.toString(m.measuredTraces()), m.requiredToolRecall().display(),
                    Long.toString(m.extraCalls()), display(m.averageModelTurns()), display(m.averageToolCalls()),
                    m.inputTokens() + " / " + display(m.averageInputTokens()),
                    m.outputTokens() + " / " + display(m.averageOutputTokens()),
                    m.p50LatencyMs() + " / " + m.p95LatencyMs())));
        }
        lines.addAll(List.of("", "## 失败与降级", "",
                "| 模型 | 返回的模型 ID | 失败与降级 | 模型异常分类 | 未通过的规则检查 | 裁判错误 |",
                "|---|---|---|---|---|---:|"));
        for (Metrics m : summary.models()) {
            lines.add(row(List.of(m.provider(), m.returnedModelIds().isEmpty() ? "—"
                    : String.join("、", m.returnedModelIds()), formatCounts(m.failures()),
                    formatCounts(m.failureDetails()), formatCounts(m.failedChecks()), Long.toString(m.judgeErrors()))));
        }
        lines.addAll(List.of("", "## 裁判分歧", "",
                "分歧指规则通过且裁判分数 ≤ 2，或规则未通过且裁判分数 ≥ 4。", ""));
        if (summary.disagreements().isEmpty()) {
            lines.add("无。");
        } else {
            lines.addAll(List.of("| 任务 | 模型 | 重复轮次 | 规则通过 | 裁判 | 裁判分数 |",
                    "|---|---|---:|---|---|---:|"));
            for (Disagreement d : summary.disagreements()) {
                lines.add(row(List.of(d.task(), d.provider(), Integer.toString(d.repetition()),
                        yes(d.rulesPassed()), d.judge(), Integer.toString(d.judgeScore()))));
            }
        }
        lines.addAll(List.of("", "## 逐次结果", "",
                "| 任务 | 模型 | 重复轮次 | 规则通过 | 推荐 | 未通过的检查 | 失败或降级 | 裁判 |",
                "|---|---|---:|---|---|---|---|---|"));
        for (Run run : runs) {
            String failed = run.rules().checks().stream().filter(check -> !check.passed())
                    .map(check -> check.name() + (check.name().equals("requiredTool") ? " " + check.detail() : ""))
                    .collect(Collectors.joining("、"));
            var judge = run.judge();
            String judgeText = judge == null ? "—" : judge.provider() + " " + (judge.score() == null
                    ? judge.status() + " " + judge.reason() : judge.score() + "/5");
            lines.add(row(List.of(run.task(), run.provider(), Integer.toString(run.repetition()), yes(run.rules().passed()),
                    run.advice() == null ? "—" : run.advice().recommendation().name(), failed.isEmpty() ? "—" : failed,
                    run.failure() == null ? "—" : run.failure(), judgeText)));
        }
        return String.join("\n", lines) + "\n";
    }

    private static void addConsistency(List<String> lines, Summary summary) {
        lines.addAll(List.of("", "## 同题多次运行的一致性", "",
                "分母是任务数，一题的 " + summary.repeat() + " 次全部相同才算一致，有一次没有回答就不算。建议和风险等级只统计 REVIEW。",
                "多数建议占比的分母是运行次数。一致不等于正确，要和通过率一起看。", "",
                "| 模型 | 建议一致 | 建议与风险等级都一致 | 多数建议占比 | 判分一致 | 所用工具一致 | 回答逐字相同 |",
                "|---|---:|---:|---:|---:|---:|---:|"));
        for (Metrics m : summary.models()) {
            EvalConsistency.Metrics c = m.consistency();
            lines.add(row(List.of(m.provider(), c.recommendation().display(), c.riskLevel().display(),
                    c.majority().display(), c.verdict().display(), c.tools().display(), c.answer().display())));
        }
        lines.addAll(List.of("", "建议不一致的任务：", ""));
        List<String> unstable = summary.models().stream().flatMap(m -> m.consistency().unstable().entrySet().stream()
                .map(task -> "- " + m.provider() + " " + task.getKey() + "：" + formatCounts(task.getValue()))).toList();
        lines.addAll(unstable.isEmpty() ? List.of("无。") : unstable);
    }

    private static String vendorDefault(Number value) {
        return value == null ? "厂商默认" : value.toString();
    }

    private static String row(List<String> columns) {
        return "| " + String.join(" | ", columns) + " |";
    }

    private static String yes(boolean value) {
        return value ? "是" : "否";
    }

    private static String formatCounts(Map<String, Long> counts) {
        return counts.isEmpty() ? "—" : counts.entrySet().stream().map(e -> e.getKey() + " " + e.getValue())
                .collect(Collectors.joining("、"));
    }

    private static String display(Double number) {
        return number == null ? "—" : String.format(Locale.ROOT, "%.2f", number);
    }
}
