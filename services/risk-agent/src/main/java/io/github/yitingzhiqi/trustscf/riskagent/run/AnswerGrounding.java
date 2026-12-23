package io.github.yitingzhiqi.trustscf.riskagent.run;

import io.github.yitingzhiqi.trustscf.common.ai.ToolStep;
import java.math.BigDecimal;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Finds answers that present invented data as looked up (T612, ADR-0036). In T611 the model sometimes called no
 * tool at all and still answered "from getReceivable: amount 100000". Two checks, both on what the run really did:
 *
 * <ol>
 *   <li>a sentence names a tool as its source, but no call of that tool succeeded in this run;</li>
 *   <li>no tool call succeeded at all, yet the answer holds a number the model was never given.</li>
 * </ol>
 *
 * It does not check that every number of an answer with successful calls came from them: answers legitimately
 * calculate, and a wrong refusal would hide a correct answer. Financing reviews check each citation instead.
 */
final class AnswerGrounding {

    private static final Pattern SENTENCE_END = Pattern.compile("[。；;！!？?\\n]");
    private static final Pattern SOURCE = Pattern.compile("来自|来源|依据|根据|返回|显示|字段|结果|查得|查到|查询到");
    /** The tool is offered, planned or reported as failed, not cited. */
    private static final Pattern NOT_A_CLAIM = Pattern.compile(
            "需要|需先|请|可以|可用|可通过|可调用|如果|若|将|无法|不能|没有|未能|未找到|未查|未返回|失败|错误|不存在|查不到|不可用");
    private static final Pattern LIST_MARKER = Pattern.compile("(?m)^[\\s>*#-]*[0-9]{1,2}[.、)）](?![0-9])");
    private static final Pattern NUMBER = Pattern.compile("[0-9]+(?:[,，][0-9]{3})*(?:\\.[0-9]+)?");

    private AnswerGrounding() {
    }

    /**
     * What the answer claims without having it, for the log and the correction; empty when nothing was found.
     *
     * @param offered names of the tools the model could call
     * @param given   text the model may repeat numbers from: question, instructions, tool descriptions
     */
    static List<String> unsupported(String answer, List<ToolStep> steps, Collection<String> offered,
            Collection<String> given) {
        if (answer == null || answer.isBlank()) {
            return List.of();
        }
        Set<String> succeeded = steps.stream().filter(s -> !s.failed()).map(ToolStep::tool)
                .collect(Collectors.toSet());
        Set<String> found = new TreeSet<>();
        for (String sentence : SENTENCE_END.split(answer)) {
            if (SOURCE.matcher(sentence).find() && !NOT_A_CLAIM.matcher(sentence).find()) {
                offered.stream().filter(tool -> !succeeded.contains(tool) && sentence.contains(tool))
                        .forEach(found::add);
            }
        }
        if (succeeded.isEmpty()) {
            Set<BigDecimal> known = new TreeSet<>();
            // An error may be repeated (an HTTP status), but not what it echoes from the arguments: the model wrote those.
            steps.forEach(step -> {
                Set<BigDecimal> reported = numbers(step.result());
                reported.removeAll(numbers(step.arguments()));
                known.addAll(reported);
            });
            given.forEach(text -> known.addAll(numbers(text)));
            if (!known.containsAll(numbers(LIST_MARKER.matcher(answer).replaceAll("")))) {
                found.add("numbers");
            }
        }
        return List.copyOf(found);
    }

    /** By value ({@code TreeSet} compares, so 100000 equals 100,000.00). */
    private static Set<BigDecimal> numbers(String text) {
        Set<BigDecimal> numbers = new TreeSet<>();
        Matcher m = NUMBER.matcher(text == null ? "" : text);
        while (m.find()) {
            numbers.add(new BigDecimal(m.group().replaceAll("[,，]", "")));
        }
        return numbers;
    }
}
