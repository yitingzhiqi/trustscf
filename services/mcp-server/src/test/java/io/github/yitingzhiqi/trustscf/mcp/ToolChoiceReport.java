package io.github.yitingzhiqi.trustscf.mcp;

import io.github.yitingzhiqi.trustscf.common.ai.ModelClientException;
import io.github.yitingzhiqi.trustscf.common.ai.ModelProvider;
import io.github.yitingzhiqi.trustscf.common.ai.ToolChatResult;
import io.github.yitingzhiqi.trustscf.common.ai.ToolStep;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;

/** Writes every run to {@code results.json} and the counts to {@code report.md}. */
final class ToolChoiceReport {

    record Step(int turn, String tool, String arguments, String result, boolean failed) {
    }

    /** @param failure why there is no answer: the turn limit or a failed model call; null otherwise */
    record Run(String task, ToolChoiceTask.Category category, String provider, String model, int attempt,
            String question, List<ToolChoiceTask.Call> required, List<Step> steps, String answer,
            ToolChoiceScore score, String failure, int inputTokens, int outputTokens, long latencyMs) {

        static Run of(ToolChoiceTask task, ModelProvider provider, int attempt, ToolChatResult result) {
            return new Run(task.id(), task.category(), provider.name(), result.model(), attempt, task.question(),
                    task.required(), result.steps().stream().map(Run::step).toList(), result.text(),
                    ToolChoiceScore.of(task, result.steps(), result.text()),
                    result.outcome() == ToolChatResult.Outcome.TURN_LIMIT ? "TURN_LIMIT" : null,
                    result.usage().inputTokens(), result.usage().outputTokens(), result.latency().toMillis());
        }

        /** Counts as a failed run, not as a missing one: a user would have got no answer either. */
        static Run failed(ToolChoiceTask task, ModelProvider provider, int attempt, ModelClientException e) {
            return new Run(task.id(), task.category(), provider.name(), null, attempt, task.question(),
                    task.required(), List.of(), null, ToolChoiceScore.of(task, List.of(), null),
                    e.kind() + ": " + e.getMessage(), 0, 0, 0);
        }

        private static Step step(ToolStep s) {
            return new Step(s.turn(), s.tool(), s.arguments(), s.result(), s.failed());
        }
    }

    private ToolChoiceReport() {
    }

    static void write(Path directory, List<Run> runs) throws IOException {
        Files.createDirectories(directory);
        Files.writeString(directory.resolve("results.json"), JsonMapper.builder()
                .enable(SerializationFeature.INDENT_OUTPUT).build().writeValueAsString(runs));
        Files.writeString(directory.resolve("report.md"), markdown(runs));
    }

    static String markdown(List<Run> runs) {
        Map<String, List<Run>> byProvider = runs.stream()
                .collect(Collectors.groupingBy(Run::provider, TreeMap::new, Collectors.toList()));
        StringBuilder out = new StringBuilder("# MCP 工具选择评测\n\n");
        row(out, "指标", byProvider.keySet());
        row(out, "---", byProvider.keySet().stream().map(p -> "---:").toList());
        metric(out, "通过（调用和回答都对）", byProvider, r -> r.score().passed());
        metric(out, "选对工具", byProvider, r -> r.score().toolsChosen());
        metric(out, "工具和参数都对", byProvider, r -> r.score().callsRight());
        metric(out, "没有多余调用", byProvider, r -> r.failure() == null && r.score().unneeded().isEmpty());
        metric(out, "回答正确", byProvider, r -> r.score().answerRight());
        metric(out, "没有得到回答", byProvider, r -> r.failure() != null);
        for (var category : ToolChoiceTask.Category.values()) {
            metric(out, "通过：" + category, byProvider, r -> r.category() == category, r -> r.score().passed());
        }
        row(out, "每题重复都通过的题数", byProvider.values().stream().map(ToolChoiceReport::steady).toList());
        row(out, "平均调用次数", byProvider.values().stream().map(l -> "%.2f"
                .formatted(l.stream().mapToInt(r -> r.steps().size()).average().orElse(0))).toList());
        row(out, "延迟中位数（秒）", byProvider.values().stream().map(l -> "%.1f"
                .formatted(l.stream().mapToLong(Run::latencyMs).sorted().skip(l.size() / 2).findFirst().orElse(0)
                        / 1000.0)).toList());
        row(out, "输入 / 输出 token", byProvider.values().stream().map(l -> l.stream().mapToLong(Run::inputTokens)
                .sum() + " / " + l.stream().mapToLong(Run::outputTokens).sum()).toList());

        out.append("\n## 按工具\n\n需要这个工具的次数里，实际调用了的次数。\n\n");
        row(out, "工具", byProvider.keySet());
        row(out, "---", byProvider.keySet().stream().map(p -> "---:").toList());
        var tools = new TreeSet<String>();
        runs.forEach(r -> r.required().forEach(c -> tools.add(c.tool())));
        for (String tool : tools) {
            metric(out, "`" + tool + "`", byProvider, r -> r.required().stream().anyMatch(c -> c.tool().equals(tool)),
                    r -> r.steps().stream().anyMatch(s -> s.tool().equals(tool)));
        }

        out.append("\n## 没通过或有多余调用的运行\n\n");
        for (Run r : runs) {
            if (!r.score().passed() || !r.score().unneeded().isEmpty()) {
                out.append("- ").append(r.score().passed() ? "多余调用" : "未通过").append(' ').append(r.task())
                        .append(' ').append(r.provider()).append(" #").append(r.attempt()).append("：")
                        .append(r.question()).append("\n  - 调用：").append(r.steps().stream()
                                .map(s -> s.tool() + s.arguments()).collect(Collectors.joining(" → ")))
                        .append("\n  - ").append(r.failure() != null ? r.failure()
                                : "回答：" + r.answer().replaceAll("\\s+", " ")).append('\n');
            }
        }
        return out.toString();
    }

    private static String steady(List<Run> runs) {
        var tasks = runs.stream().collect(Collectors.groupingBy(Run::task));
        return tasks.values().stream().filter(l -> l.stream().allMatch(r -> r.score().passed())).count() + "/"
                + tasks.size();
    }

    private static void metric(StringBuilder out, String name, Map<String, List<Run>> byProvider,
            Predicate<Run> hit) {
        metric(out, name, byProvider, r -> true, hit);
    }

    private static void metric(StringBuilder out, String name, Map<String, List<Run>> byProvider,
            Predicate<Run> counted, Predicate<Run> hit) {
        List<String> cells = new ArrayList<>();
        for (List<Run> runs : byProvider.values()) {
            List<Run> all = runs.stream().filter(counted).toList();
            cells.add(all.stream().filter(hit).count() + "/" + all.size());
        }
        row(out, name, cells);
    }

    private static void row(StringBuilder out, String name, Iterable<String> cells) {
        out.append("| ").append(name).append(" | ").append(String.join(" | ", cells)).append(" |\n");
    }
}
