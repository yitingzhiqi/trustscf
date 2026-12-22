package io.github.yitingzhiqi.trustscf.riskagent.review;

import io.github.yitingzhiqi.trustscf.common.ai.ToolChatResult;
import io.github.yitingzhiqi.trustscf.common.ai.ToolStep;
import io.github.yitingzhiqi.trustscf.riskagent.review.RiskAdvice.Downgrade;
import io.github.yitingzhiqi.trustscf.riskagent.review.RiskAdvice.Evidence;
import io.github.yitingzhiqi.trustscf.riskagent.review.RiskAdvice.Recommendation;
import io.github.yitingzhiqi.trustscf.riskagent.review.RiskAdvice.RiskLevel;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Reads the model's final answer as {@link RiskAdvice} and checks it against the run (T303). The model is
 * trusted for nothing it cannot back up:
 *
 * <ul>
 *   <li>an answer that is not the requested JSON, or breaks a limit, becomes {@code MANUAL_REVIEW / UNREADABLE};</li>
 *   <li>every citation is checked against the successful calls of the cited tool in this run: the field must
 *       name a property of the result (an index alone names none) and the value must appear in it. A citation
 *       that fails is kept, marked {@code verified=false};</li>
 *   <li>{@code APPROVE} or {@code REJECT} with no citation, or with any unverified one, becomes
 *       {@code MANUAL_REVIEW / UNVERIFIED_EVIDENCE}: a person must not be nudged by facts the model made up.</li>
 * </ul>
 *
 * Numbers compare by value ({@code 98000} cites {@code 98000.00}). The check proves that the value came out of that tool, not that it came out of that exact field; it is a
 * cheap guard against invented facts, not a proof of correct reasoning.
 */
final class AdviceParser {

    static final int MAX_SUMMARY = 1000;
    static final int MAX_REASONS = 10;
    static final int MAX_REASON = 300;
    static final int MAX_EVIDENCE = 20;
    static final int MAX_EVIDENCE_TEXT = 200;

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Pattern NUMBER = Pattern.compile("-?[0-9]{1,30}(\\.[0-9]{1,30})?");
    /** A number not glued to a word, an id like {@code AR-2026-0042} or another number. */
    private static final Pattern NUMBER_IN_TEXT =
            Pattern.compile("(?<![A-Za-z0-9_.-])-?[0-9]{1,30}(\\.[0-9]{1,30})?(?![A-Za-z0-9_.-])");

    private AdviceParser() {
    }

    static RiskAdvice parse(ToolChatResult run) {
        if (run.outcome() != ToolChatResult.Outcome.ANSWERED || run.text() == null) {
            return unreadable(Downgrade.TURN_LIMIT);
        }
        JsonNode root = readObject(run.text());
        if (root == null) {
            return unreadable(Downgrade.UNREADABLE);
        }
        Recommendation recommendation = enumValue(Recommendation.class, root.path("recommendation"));
        RiskLevel riskLevel = enumValue(RiskLevel.class, root.path("riskLevel"));
        String summary = text(root.path("summary"), MAX_SUMMARY);
        List<String> reasons = new ArrayList<>();
        JsonNode reasonNodes = root.path("reasons");
        List<Evidence> evidence = new ArrayList<>();
        JsonNode evidenceNodes = root.path("evidence");
        if (recommendation == null || riskLevel == null || summary == null || !reasonNodes.isArray()
                || reasonNodes.size() > MAX_REASONS || !evidenceNodes.isArray() || evidenceNodes.size() > MAX_EVIDENCE) {
            return unreadable(Downgrade.UNREADABLE);
        }
        for (JsonNode node : reasonNodes) {
            String reason = text(node, MAX_REASON);
            if (reason == null) {
                return unreadable(Downgrade.UNREADABLE);
            }
            reasons.add(reason);
        }
        for (JsonNode node : evidenceNodes) {
            String tool = text(node.path("tool"), MAX_EVIDENCE_TEXT);
            String field = text(node.path("field"), MAX_EVIDENCE_TEXT);
            JsonNode valueNode = node.path("value");
            boolean scalar = valueNode.isString() || valueNode.isNumber() || valueNode.isBoolean();
            String value = scalar ? valueNode.asString().trim() : valueNode.isContainer() || valueNode.isNull() ? valueNode.toString() : "";
            if (tool == null || field == null || value.isEmpty()) {
                return unreadable(Downgrade.UNREADABLE);
            }
            // A list, an object or null as value (models do quote whole windows) cannot be matched reliably: it is kept,
            // shortened, as unverified evidence rather than failing the whole answer.
            boolean verified = scalar && verified(run.steps(), tool, field, value);
            evidence.add(new Evidence(tool, field, shorten(value), verified));
        }
        Downgrade downgrade = null;
        if (recommendation != Recommendation.MANUAL_REVIEW
                && (evidence.isEmpty() || evidence.stream().anyMatch(e -> !e.verified()))) {
            downgrade = Downgrade.UNVERIFIED_EVIDENCE;
            recommendation = Recommendation.MANUAL_REVIEW;
        }
        return new RiskAdvice(recommendation, riskLevel, summary, reasons, evidence, downgrade);
    }

    private static RiskAdvice unreadable(Downgrade why) {
        return new RiskAdvice(Recommendation.MANUAL_REVIEW, null, null, List.of(), List.of(), why);
    }

    /** The answer as one JSON object; a Markdown code fence or words around it are tolerated. */
    private static JsonNode readObject(String answer) {
        int start = answer.indexOf('{');
        int end = answer.lastIndexOf('}');
        if (start < 0 || end <= start) {
            return null;
        }
        try {
            JsonNode node = JSON.readTree(answer.substring(start, end + 1));
            return node != null && node.isObject() ? node : null;
        } catch (JacksonException e) {
            return null;
        }
    }

    private static <E extends Enum<E>> E enumValue(Class<E> type, JsonNode node) {
        if (!node.isString()) {
            return null;
        }
        try {
            return Enum.valueOf(type, node.asString().trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static String shorten(String value) {
        return value.length() <= MAX_EVIDENCE_TEXT ? value : value.substring(0, MAX_EVIDENCE_TEXT - 1) + "…";
    }

    /** A non-blank scalar as trimmed text within {@code max} characters, else null. */
    private static String text(JsonNode node, int max) {
        if (!node.isString() && !node.isNumber() && !node.isBoolean()) {
            return null;
        }
        String s = node.asString().trim();
        return s.isEmpty() || s.length() > max ? null : s;
    }

    static boolean verified(List<ToolStep> steps, String tool, String field, String value) {
        String key = lastSegment(field);
        if (key == null) {
            return false;
        }
        BigDecimal number = number(value);
        for (ToolStep step : steps) {
            if (step.failed() || !step.tool().equals(tool) || !propertyNames(step.result()).contains(key)) {
                continue;
            }
            String result = step.result();
            if (number != null ? containsNumber(result, number) : containsToken(result, value)) {
                return true;
            }
        }
        return false;
    }

    /** Every property name anywhere in a JSON result; empty when the result is not JSON. */
    private static Set<String> propertyNames(String result) {
        Set<String> names = new HashSet<>();
        try {
            collect(JSON.readTree(result), names);
        } catch (JacksonException e) {
            return Set.of();
        }
        return names;
    }

    private static void collect(JsonNode node, Set<String> names) {
        if (node == null) {
            return;
        }
        if (node.isObject()) {
            for (var entry : node.properties()) {
                names.add(entry.getKey());
                collect(entry.getValue(), names);
            }
        } else if (node.isArray()) {
            for (JsonNode child : node) {
                collect(child, names);
            }
        }
    }

    /** A plain decimal number ({@code 98000}, {@code -2.5}), else null; {@code 1e3} and the like are text. */
    private static BigDecimal number(String value) {
        return NUMBER.matcher(value).matches() ? new BigDecimal(value) : null;
    }

    /** Whether some number written in {@code text} equals {@code number}: {@code 98000} matches {@code 98000.00}. */
    private static boolean containsNumber(String text, BigDecimal number) {
        Matcher m = NUMBER_IN_TEXT.matcher(text);
        while (m.find()) {
            if (new BigDecimal(m.group()).compareTo(number) == 0) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether {@code text} contains {@code token} not as part of a longer ASCII word or number: {@code 980}
     * does not match inside {@code 98000}, {@code REQUEST} not inside {@code REQUESTED}. Chinese text has no
     * such boundaries and matches as a plain substring.
     */
    static boolean containsToken(String text, String token) {
        for (int i = text.indexOf(token); i >= 0; i = text.indexOf(token, i + 1)) {
            int end = i + token.length();
            boolean startOk = !asciiWord(token.charAt(0)) || i == 0
                    || !(asciiWord(text.charAt(i - 1)) || text.charAt(i - 1) == '.');
            boolean endOk = !asciiWord(token.charAt(token.length() - 1)) || end == text.length()
                    || !(asciiWord(text.charAt(end))
                            || text.charAt(end) == '.' && end + 1 < text.length() && Character.isDigit(text.charAt(end + 1)));
            if (startOk && endOk) {
                return true;
            }
        }
        return false;
    }

    private static boolean asciiWord(char c) {
        return c < 128 && (Character.isLetterOrDigit(c) || c == '_' || c == '-');
    }

    /** {@code excursionWindows[0].maxCelsius} → {@code maxCelsius}; null when no name is left. */
    private static String lastSegment(String field) {
        String[] parts = field.split("[.\\[\\]]");
        for (int i = parts.length - 1; i >= 0; i--) {
            String p = parts[i].trim();
            if (!p.isEmpty() && !p.chars().allMatch(Character::isDigit)) {
                return p;
            }
        }
        return null;
    }
}
