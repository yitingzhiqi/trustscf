package io.github.yitingzhiqi.trustscf.rageval;

import io.github.yitingzhiqi.trustscf.rageval.EvalQuestion.Category;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.function.Predicate;

/** Aggregates results into the numbers T207 reports, and renders them as Markdown. */
public final class Report {

    /** One row of the threshold sweep (see {@link #calibrate}). */
    public record CalibrationRow(double threshold, int answerableGated, int answerableCorrectKnown,
            int answerableUnknown, int unanswerableGated, int unanswerableRefused, int unanswerableUnknown) {
    }

    private Report() {
    }

    /** Thresholds swept by {@link #calibrate}: 0.00 to 0.80 in steps of 0.05. */
    static final double[] THRESHOLDS = java.util.stream.IntStream.rangeClosed(0, 16).mapToDouble(i -> i * 0.05)
            .toArray();

    /**
     * Replays the pre-model gate ({@code min-rerank-score}) offline from the recorded best rerank scores. Above the
     * threshold the observed outcome is kept. A question the run itself gated (refused with {@code NO_EVIDENCE} at
     * the running threshold) never reached the model, so at a lower threshold its outcome is unknown and is counted
     * apart instead of guessed. Questions without a rerank score are left out (the gate does not apply to them).
     */
    public static List<CalibrationRow> calibrate(List<QuestionResult> results, boolean useJudge) {
        List<CalibrationRow> rows = new ArrayList<>();
        for (double t : THRESHOLDS) {
            int aGated = 0;
            int aCorrect = 0;
            int aUnknown = 0;
            int uGated = 0;
            int uRefused = 0;
            int uUnknown = 0;
            for (QuestionResult r : results) {
                if (r.topRerankScore() == null || r.error() != null) {
                    continue;
                }
                boolean gated = r.topRerankScore() < t;
                if (r.answerable()) {
                    if (gated) {
                        aGated++;
                    } else if (r.gated()) {
                        aUnknown++;
                    } else if (Boolean.TRUE.equals(correct(r, useJudge))) {
                        aCorrect++;
                    }
                } else {
                    if (gated) {
                        uGated++;
                    }
                    if (gated || !r.answered() && !r.gated()) {
                        uRefused++;
                    } else if (r.gated()) {
                        uUnknown++;
                    }
                }
            }
            rows.add(new CalibrationRow(t, aGated, aCorrect, aUnknown, uGated, uRefused, uUnknown));
        }
        return rows;
    }

    static Boolean correct(QuestionResult r, boolean useJudge) {
        return useJudge ? r.judgeCorrect() : Boolean.valueOf(r.ruleCorrect());
    }

    /**
     * Headline numbers, also written to {@code summary.json}. The hard set (T610) is under {@code hard}, so the other
     * numbers stay comparable with the runs before it existed.
     */
    public static Map<String, Object> summary(List<QuestionResult> results, boolean judged) {
        Map<String, Object> s = summarise(filter(results, r -> !r.category().hard()), judged);
        List<QuestionResult> hard = filter(results, r -> r.category().hard());
        if (!hard.isEmpty()) {
            s.put("hard", hardSummary(hard, judged));
        }
        return s;
    }

    /**
     * Retrieval of a hard question counts only when all of its evidence is found: {@code allEvidence@k} is the share
     * of questions with every statement within the first k hits, {@code evidenceRecall@k} the share of statements.
     */
    private static Map<String, Object> hardSummary(List<QuestionResult> hard, boolean judged) {
        Map<String, Object> s = new LinkedHashMap<>();
        List<QuestionResult> answerable = filter(hard, QuestionResult::answerable);
        List<QuestionResult> none = filter(hard, r -> !r.answerable());
        // Without the evidence's chunks (lookup failed, or the search did) a rank is unknown, not a miss.
        List<QuestionResult> measured = filter(answerable, r -> !r.evidenceRanks().isEmpty());
        List<Integer> evidence = measured.stream().flatMap(r -> r.evidenceRanks().stream()).toList();
        s.put("questions", hard.size());
        s.put("errors", count(hard, r -> r.error() != null));
        s.put("retrievalUnmeasured", answerable.size() - measured.size());
        for (int k : new int[] {1, 3, 5, 8, 20}) {
            s.put("evidenceRecall@" + k, ratio((int) evidence.stream().filter(r -> r > 0 && r <= k).count(),
                    evidence.size()));
            s.put("allEvidence@" + k, ratio(count(measured, r -> within(r.goldRank(), k)), measured.size()));
        }
        for (int k : new int[] {5, 10, 30}) {
            s.put("vectorRoute@" + k, ratio(count(measured, r -> within(r.goldVectorRank(), k)), measured.size()));
            s.put("keywordRoute@" + k, ratio(count(measured, r -> within(r.goldKeywordRank(), k)),
                    measured.size()));
            s.put("fused@" + k, ratio(count(measured, r -> within(r.goldFusedRank(), k)), measured.size()));
        }
        s.put("answerableAnswered", ratio(count(answerable, QuestionResult::answered), answerable.size()));
        s.put("answerableRuleCorrect", ratio(count(answerable, QuestionResult::ruleCorrect), answerable.size()));
        s.put("nearMissRefused", ratio(count(none, r -> !r.answered() && r.error() == null), none.size()));
        if (judged) {
            s.put("answerableJudgeCorrect", ratio(count(answerable, r -> Boolean.TRUE.equals(r.judgeCorrect())),
                    answerable.size()));
            List<QuestionResult> supported = filter(answerable, r -> r.judge() != null
                    && r.judge().answerSupported() != null);
            s.put("answerSupported", ratio(count(supported, r -> r.judge().answerSupported()), supported.size()));
            s.put("judgeFailures", count(hard, r -> r.error() == null && r.judgeCorrect() == null));
        }
        return s;
    }

    private static boolean within(Integer rank, int k) {
        return rank != null && rank <= k;
    }

    private static Map<String, Object> summarise(List<QuestionResult> results, boolean judged) {
        Map<String, Object> s = new LinkedHashMap<>();
        List<QuestionResult> single = filter(results,
                r -> r.category() == Category.FACT || r.category() == Category.REVISION);
        List<QuestionResult> answerable = filter(results, QuestionResult::answerable);
        List<QuestionResult> none = filter(results, r -> !r.answerable());
        s.put("questions", results.size());
        s.put("errors", count(results, r -> r.error() != null));
        Map<String, Long> perCategory = new TreeMap<>();
        results.forEach(r -> perCategory.merge(r.category().name(), 1L, Long::sum));
        s.put("perCategory", perCategory);
        for (int k : new int[] {1, 3, 5, 10}) {
            s.put("recall@" + k, ratio(count(single, r -> r.goldRank() != null && r.goldRank() <= k), single.size()));
        }
        s.put("mrr@10", single.isEmpty() ? 0.0 : single.stream()
                .mapToDouble(r -> r.goldRank() == null || r.goldRank() > 10 ? 0 : 1.0 / r.goldRank()).sum()
                / single.size());
        // Each route measured on its own candidates (T209 search debug output), then the fusion before reranking.
        for (int k : new int[] {1, 5, 10, 30}) {
            int n = k;
            s.put("vectorRoute@" + k, ratio(count(single, r -> r.goldVectorRank() != null && r.goldVectorRank() <= n),
                    single.size()));
            s.put("keywordRoute@" + k, ratio(count(single,
                    r -> r.goldKeywordRank() != null && r.goldKeywordRank() <= n), single.size()));
            s.put("fused@" + k, ratio(count(single, r -> r.goldFusedRank() != null && r.goldFusedRank() <= n),
                    single.size()));
        }
        List<QuestionResult> cross = filter(results, r -> r.category() == Category.CROSS);
        s.put("crossAllDocsFound", ratio(count(cross, r -> Boolean.TRUE.equals(r.allDocsFound())), cross.size()));

        s.put("answerableAnswered", ratio(count(answerable, QuestionResult::answered), answerable.size()));
        s.put("answerableRuleCorrect", ratio(count(answerable, QuestionResult::ruleCorrect), answerable.size()));
        s.put("unanswerableRefused", ratio(count(none, r -> !r.answered() && r.error() == null), none.size()));
        List<QuestionResult> answeredAnswerable = filter(answerable, QuestionResult::answered);
        s.put("citesExpectedDoc", ratio(count(answeredAnswerable, r -> Boolean.TRUE.equals(r.citesExpected())),
                answeredAnswerable.size()));
        s.put("citationPrecision", answeredAnswerable.isEmpty() ? 0.0 : answeredAnswerable.stream()
                .mapToDouble(r -> r.citationPrecision() == null ? 0 : r.citationPrecision()).average().orElse(0));
        Map<String, Long> refusals = new TreeMap<>();
        results.stream().filter(r -> !r.answered() && r.refusalReason() != null)
                .forEach(r -> refusals.merge((r.answerable() ? "answerable." : "unanswerable.") + r.refusalReason(),
                        1L, Long::sum));
        s.put("refusals", refusals);
        if (judged) {
            List<QuestionResult> withVerdict = filter(results, r -> r.judgeCorrect() != null);
            s.put("judgeFailures", count(results, r -> r.error() == null && r.judgeCorrect() == null));
            s.put("answerableJudgeCorrect", ratio(count(answerable, r -> Boolean.TRUE.equals(r.judgeCorrect())),
                    answerable.size()));
            s.put("unanswerableJudgeCorrect", ratio(count(none, r -> Boolean.TRUE.equals(r.judgeCorrect())),
                    none.size()));
            int cited = 0;
            int supported = 0;
            for (QuestionResult r : results) {
                if (r.judge() != null) {
                    cited += r.judge().citationSupport().size();
                    supported += (int) r.judge().citationSupport().values().stream().filter(b -> b).count();
                }
            }
            List<QuestionResult> judgedAnswers = filter(answerable, r -> r.judge() != null
                    && r.judge().answerSupported() != null);
            s.put("answerSupported", ratio(count(judgedAnswers, r -> r.judge().answerSupported()),
                    judgedAnswers.size()));
            s.put("citationsJudged", cited);
            s.put("citationSupport", ratio(supported, cited));
            List<QuestionResult> both = filter(withVerdict, r -> r.answered());
            s.put("ruleJudgeAgreement", ratio(count(both, r -> r.ruleCorrect() == r.judgeCorrect()), both.size()));
            int in = 0;
            int out = 0;
            for (QuestionResult r : results) {
                if (r.judge() != null) {
                    in += r.judge().inputTokens();
                    out += r.judge().outputTokens();
                }
            }
            s.put("judgeInputTokens", in);
            s.put("judgeOutputTokens", out);
        }
        long[] answerMs = results.stream().filter(r -> r.error() == null).mapToLong(QuestionResult::answerMillis)
                .sorted().toArray();
        s.put("answerMillisP50", percentile(answerMs, 50));
        s.put("answerMillisP90", percentile(answerMs, 90));
        return s;
    }

    public static String markdown(Map<String, Object> s, List<QuestionResult> results,
            List<CalibrationRow> calibration, String header) {
        StringBuilder b = new StringBuilder();
        b.append("# RAG 评测结果\n\n").append(header).append("\n\n");
        b.append("## 概览\n\n| 指标 | 值 |\n|---|---|\n");
        for (Map.Entry<String, Object> e : s.entrySet()) {
            if (!e.getKey().equals("hard")) {
                b.append("| ").append(e.getKey()).append(" | ").append(format(e.getValue())).append(" |\n");
            }
        }
        if (s.get("hard") instanceof Map<?, ?> hard) {
            b.append("\n## 难题集\n\n检索按“答案需要的全部依据都找到”计；上面的概览不含难题。\n\n| 指标 | 值 |\n|---|---|\n");
            hard.forEach((k, v) -> b.append("| ").append(k).append(" | ").append(format(v)).append(" |\n"));
        }
        b.append("\n## 分类别\n\n| 类别 | 题数 | 作答 | 规则判对 | 裁判判对 |\n|---|---|---|---|---|\n");
        for (Category c : Category.values()) {
            List<QuestionResult> rs = filter(results, r -> r.category() == c);
            if (rs.isEmpty()) {
                continue;
            }
            b.append("| ").append(c).append(" | ").append(rs.size()).append(" | ")
                    .append(count(rs, QuestionResult::answered)).append(" | ")
                    .append(count(rs, QuestionResult::ruleCorrect)).append(" | ")
                    .append(rs.stream().anyMatch(r -> r.judgeCorrect() != null)
                            ? String.valueOf(count(rs, r -> Boolean.TRUE.equals(r.judgeCorrect()))) : "-")
                    .append(" |\n");
        }
        b.append("\n## 拒答门槛扫描（min-rerank-score）\n\n");
        b.append("可答被拒：可答题被门槛拦下；可答答对：门槛之上、结果已知且答对；无答案门槛拦下：不调模型就拒；"
                + "无答案被拒：门槛或模型拒答合计；“未知”是本次运行被门槛拦下、没调过模型的题。\n\n");
        b.append("| 门槛 | 可答被拒 | 可答答对 | 可答未知 | 无答案门槛拦下 | 无答案被拒 | 无答案未知 |\n"
                + "|---|---|---|---|---|---|---|\n");
        for (CalibrationRow r : calibration) {
            b.append(String.format(Locale.ROOT, "| %.2f | %d | %d | %d | %d | %d | %d |%n", r.threshold(),
                    r.answerableGated(), r.answerableCorrectKnown(), r.answerableUnknown(), r.unanswerableGated(),
                    r.unanswerableRefused(), r.unanswerableUnknown()));
        }
        b.append("\n## 未通过或需复核的题\n\n答案错、引用有问题、裁判失败或调用失败的题都列在这里。\n\n"
                + "| 题 | 结果 | 规则 | 裁判 | 最高重排分 | 金标片段排名 | 说明 |\n|---|---|---|---|---|---|---|\n");
        for (QuestionResult r : results) {
            List<String> problems = problems(r);
            if (problems.isEmpty()) {
                continue;
            }
            String note = String.join("；", problems)
                    + (r.judge() != null && r.judge().reason() != null && !r.judge().reason().isBlank()
                            ? "。裁判：" + r.judge().reason() : "");
            b.append("| `").append(r.id()).append("` | ")
                    .append(r.answered() ? "作答" : Objects.toString(r.refusalReason(), "-")).append(" | ")
                    .append(r.ruleCorrect() ? "对" : "错").append(" | ")
                    .append(r.judgeCorrect() == null ? "-" : r.judgeCorrect() ? "对" : "错").append(" | ")
                    .append(r.topRerankScore() == null ? "-" : String.format(Locale.ROOT, "%.2f", r.topRerankScore()))
                    .append(" | ").append(r.goldRank() == null ? "-" : r.goldRank()).append(" | ")
                    .append(note.replace("|", "\\|").replace("\n", " ")).append(" |\n");
        }
        return b.toString();
    }

    /** Why a question needs a look: wrong answer, citation trouble, a judge failure or a knowledge error. */
    static List<String> problems(QuestionResult r) {
        List<String> out = new ArrayList<>();
        if (r.error() != null) {
            out.add("调用失败 " + r.error());
            return out;
        }
        if (!r.ruleCorrect()) {
            out.add("规则判错");
        }
        if (Boolean.FALSE.equals(r.judgeCorrect())) {
            out.add("裁判判错");
        }
        if (Boolean.FALSE.equals(r.citesExpected())) {
            out.add("没有引用应引文档");
        }
        if (r.judge() != null) {
            if (r.judge().error() != null) {
                out.add("裁判失败 " + r.judge().error());
            }
            if (Boolean.FALSE.equals(r.judge().answerSupported())) {
                out.add("回答未被引用完整支撑");
            }
            List<Integer> unsupported = r.judge().citationSupport().entrySet().stream().filter(e -> !e.getValue())
                    .map(Map.Entry::getKey).sorted().toList();
            if (!unsupported.isEmpty()) {
                out.add("引用无依据 " + unsupported);
            }
        }
        return out;
    }

    private static String format(Object v) {
        if (v instanceof Double d) {
            return String.format(Locale.ROOT, "%.3f", d);
        }
        return String.valueOf(v);
    }

    private static List<QuestionResult> filter(List<QuestionResult> rs, Predicate<QuestionResult> p) {
        return rs.stream().filter(p).toList();
    }

    private static int count(List<QuestionResult> rs, Predicate<QuestionResult> p) {
        return (int) rs.stream().filter(p).count();
    }

    private static double ratio(int part, int whole) {
        return whole == 0 ? 0.0 : (double) part / whole;
    }

    static long percentile(long[] sorted, int p) {
        if (sorted.length == 0) {
            return 0;
        }
        long[] copy = Arrays.copyOf(sorted, sorted.length);
        Arrays.sort(copy);
        int index = (int) Math.ceil(p / 100.0 * copy.length) - 1;
        return copy[Math.max(0, Math.min(index, copy.length - 1))];
    }
}
