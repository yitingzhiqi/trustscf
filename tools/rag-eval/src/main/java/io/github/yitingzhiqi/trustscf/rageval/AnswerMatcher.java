package io.github.yitingzhiqi.trustscf.rageval;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Rule check of an answer against a fact value. Both sides are normalised (whitespace and digit-grouping commas
 * removed, {@code 2027年1月10日} written as {@code 2027-01-10}, {@code 10天} as {@code 10日}, full-width % and
 * digits made ASCII), then every
 * matcher must occur. A matcher that starts with a digit must not be glued to a digit or a decimal point on its
 * left, so {@code 5日} is not found inside {@code 15日}, nor follow a minus sign, so {@code 7℃} is not found in
 * {@code -7℃}. A matcher may list alternatives separated by {@code |}; one of them is enough.
 */
public final class AnswerMatcher {

    private static final Pattern DATE = Pattern.compile("^\\d{4}-\\d{2}-\\d{2}$");
    private static final Pattern CN_DATE = Pattern.compile("(\\d{4})年(\\d{1,2})月(\\d{1,2})日");
    /** A number with the unit written after it in the generated documents. */
    private static final Pattern QUANTITY = Pattern.compile(
            "-?\\d+(?:\\.\\d+)?(?:%|℃|元/托盘/天|元/吨|元|吨|个工作日|个托盘位|个月|分钟|日|天|年|人)?");
    private static final Pattern DIGIT_COMMA = Pattern.compile("(?<=\\d),(?=\\d{3})");
    /** {@code 10 天} and {@code 10 日} say the same; the documents use both. */
    private static final Pattern DAYS = Pattern.compile("(?<=\\d)天");

    private AnswerMatcher() {
    }

    /**
     * Derives the matchers for a fact value: a date or a value without digits must appear whole; otherwise each
     * number with its unit must appear (so {@code 合同签订后 5 日内} is satisfied by {@code 5日内交货}).
     */
    public static List<String> matchersFor(String value) {
        String v = normalise(value);
        if (DATE.matcher(v).matches() || v.chars().noneMatch(Character::isDigit)) {
            return List.of(v);
        }
        List<String> out = new ArrayList<>();
        Matcher m = QUANTITY.matcher(v);
        while (m.find()) {
            out.add(m.group());
        }
        return out.isEmpty() ? List.of(v) : List.copyOf(out);
    }

    /** True when every matcher occurs in the normalised text; false for an empty matcher list. */
    public static boolean matches(String text, List<String> matchers) {
        if (text == null || matchers.isEmpty()) {
            return false;
        }
        String t = normalise(text);
        for (String matcher : matchers) {
            if (Arrays.stream(matcher.split("\\|")).noneMatch(m -> containsAtBoundary(t, normalise(m)))) {
                return false;
            }
        }
        return true;
    }

    static String normalise(String s) {
        StringBuilder b = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (Character.isWhitespace(c)) {
                continue;
            }
            if (c >= '０' && c <= '９') {
                c = (char) ('0' + (c - '０'));
            } else if (c == '％') {
                c = '%';
            } else if (c == '－') {
                c = '-';
            }
            b.append(c);
        }
        String t = DAYS.matcher(DIGIT_COMMA.matcher(b).replaceAll("")).replaceAll("日");
        Matcher m = CN_DATE.matcher(t);
        StringBuilder out = new StringBuilder();
        while (m.find()) {
            m.appendReplacement(out, String.format("%s-%02d-%02d", m.group(1), Integer.parseInt(m.group(2)),
                    Integer.parseInt(m.group(3))));
        }
        m.appendTail(out);
        return out.toString();
    }

    private static boolean containsAtBoundary(String text, String needle) {
        if (needle.isEmpty()) {
            return true;
        }
        boolean numeric = Character.isDigit(needle.charAt(0)) || needle.charAt(0) == '-';
        int from = 0;
        while (true) {
            int at = text.indexOf(needle, from);
            if (at < 0) {
                return false;
            }
            if (!numeric || at == 0 || !isNumberChar(text.charAt(at - 1)) && !isMinusSign(text, at - 1, needle)) {
                int end = at + needle.length();
                // A bare number must not continue into more digits either (30 inside 300).
                boolean endsInDigit = Character.isDigit(needle.charAt(needle.length() - 1));
                if (!numeric || !endsInDigit || end >= text.length() || !isNumberChar(text.charAt(end))) {
                    return true;
                }
            }
            from = at + 1;
        }
    }

    /**
     * A {@code -} right before a positive number is its sign ({@code 至-7℃}), unless it follows a digit or a unit and
     * so is a range dash ({@code 1℃-6℃}). An expected negative value carries its own sign and is matched whole.
     */
    private static boolean isMinusSign(String text, int at, String needle) {
        if (text.charAt(at) != '-' || needle.charAt(0) == '-') {
            return false;
        }
        if (at == 0) {
            return true;
        }
        char before = text.charAt(at - 1);
        return !Character.isDigit(before) && before != '℃' && before != '%';
    }

    private static boolean isNumberChar(char c) {
        return Character.isDigit(c) || c == '.';
    }
}
