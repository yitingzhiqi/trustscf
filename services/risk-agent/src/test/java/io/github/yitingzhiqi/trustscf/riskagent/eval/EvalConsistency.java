package io.github.yitingzhiqi.trustscf.riskagent.eval;

import io.github.yitingzhiqi.trustscf.riskagent.eval.EvalReports.Rate;
import io.github.yitingzhiqi.trustscf.riskagent.eval.EvalReports.Run;
import io.github.yitingzhiqi.trustscf.riskagent.eval.EvalReports.ToolCall;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Do repeated runs of the same task agree with each other (T611, ADR-0035)? This says nothing about being right:
 * a model that always gives the same wrong advice is consistent, so read it next to the pass rate.
 */
final class EvalConsistency {

    private static final String NO_ANSWER = "NO_ANSWER";

    /**
     * Every rate counts tasks whose repetitions all agree. A task with a run that gave no answer never agrees, so
     * an outage cannot look like stability.
     *
     * @param recommendation financing reviews with one recommendation
     * @param riskLevel      financing reviews with one recommendation and one risk level
     * @param majority       financing review runs that gave their task's most common recommendation
     * @param verdict        tasks whose runs all pass or all fail the rules
     * @param tools          tasks whose runs used the same set of tools
     * @param answer         tasks whose answers are identical, character for character
     * @param unstable       recommendation counts of the financing reviews that disagree, by task
     */
    record Metrics(Rate recommendation, Rate riskLevel, Rate majority, Rate verdict, Rate tools, Rate answer,
            Map<String, Map<String, Long>> unstable) {
    }

    private EvalConsistency() {
    }

    /** The runs of one model. */
    static Metrics of(List<Run> runs) {
        Map<String, List<Run>> all = byTask(runs);
        Map<String, List<Run>> reviews = byTask(runs.stream()
                .filter(run -> run.category() == EvalTasks.Category.REVIEW).toList());
        var unstable = new LinkedHashMap<String, Map<String, Long>>();
        long majority = 0;
        long reviewRuns = 0;
        for (var review : reviews.entrySet()) {
            Map<String, Long> counts = review.getValue().stream().collect(Collectors.groupingBy(
                    EvalConsistency::recommendation, TreeMap::new, Collectors.counting()));
            reviewRuns += review.getValue().size();
            majority += counts.entrySet().stream().filter(entry -> !entry.getKey().equals(NO_ANSWER))
                    .mapToLong(Map.Entry::getValue).max().orElse(0);
            if (counts.size() > 1 || counts.containsKey(NO_ANSWER)) {
                unstable.put(review.getKey(), counts);
            }
        }
        return new Metrics(agreeing(reviews, EvalConsistency::recommendation),
                agreeing(reviews, run -> recommendation(run) + "/" + (run.advice() == null ? null
                        : run.advice().riskLevel())),
                Rate.of(majority, reviewRuns),
                agreeing(all, run -> run.rules().passed()),
                agreeing(all, run -> run.toolCalls().stream().map(ToolCall::tool)
                        .collect(Collectors.toCollection(TreeSet::new))),
                agreeing(all, Run::answer), unstable);
    }

    private static Map<String, List<Run>> byTask(List<Run> runs) {
        return runs.stream().collect(Collectors.groupingBy(Run::task, LinkedHashMap::new, Collectors.toList()));
    }

    private static Rate agreeing(Map<String, List<Run>> tasks, Function<Run, Object> conclusion) {
        long agreeing = tasks.values().stream()
                .filter(runs -> runs.stream().noneMatch(EvalConsistency::unanswered)
                        && runs.stream().map(conclusion).distinct().count() == 1)
                .count();
        return Rate.of(agreeing, tasks.size());
    }

    private static boolean unanswered(Run run) {
        return run.answer() == null || run.answer().isBlank();
    }

    private static String recommendation(Run run) {
        return unanswered(run) || run.advice() == null ? NO_ANSWER : run.advice().recommendation().name();
    }
}
