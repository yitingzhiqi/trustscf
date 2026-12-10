package io.github.yitingzhiqi.trustscf.p2demo;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import tools.jackson.databind.JsonNode;

/**
 * What the demo asserts about an answer of {@code POST /api/knowledge/answer}. Each method returns the
 * problems found, empty when the answer is as the story expects; the driver stops on the first non-empty list,
 * so the demo never prints a wrong answer as a success.
 */
final class Checks {

    private Checks() {
    }

    /** {@code docId:vN} of every cited passage, in citation order. */
    static Set<String> cited(JsonNode answer) {
        Set<String> keys = new LinkedHashSet<>();
        for (JsonNode c : answer.path("citations")) {
            keys.add(c.path("docId").asString() + ":v" + c.path("version").asInt());
        }
        return keys;
    }

    static List<String> check(JsonNode answer, Story.Question q) {
        List<String> problems = new ArrayList<>();
        boolean answered = answer.path("answered").asBoolean(false);
        if (answered != q.answered()) {
            problems.add(q.answered()
                    ? "expected an answer, got a refusal (" + answer.path("refusalReason").asString("") + ")"
                    : "expected a refusal, got an answer citing " + cited(answer));
            return problems;
        }
        if (!answered) {
            if (!answer.path("citations").isEmpty()) {
                problems.add("a refusal must not cite anything");
            }
            return problems;
        }
        Set<String> cited = cited(answer);
        for (String key : q.mustCite()) {
            if (!cited.contains(key)) {
                problems.add("does not cite " + key + " (cites " + cited + ")");
            }
        }
        String text = answer.path("answer").asString("");
        for (String figure : q.mustSay()) {
            if (!text.contains(figure)) {
                problems.add("does not state " + figure);
            }
        }
        for (JsonNode c : answer.path("citations")) {
            if (!"VERIFIED".equals(c.path("verification").asString())) {
                problems.add("citation [" + c.path("number").asInt() + "] is " + c.path("verification").asString()
                        + ", expected VERIFIED");
            }
        }
        return problems;
    }

    /**
     * After the original of {@code tamperedKey} was edited in S3: knowledge must flag it, must not cite it, and
     * the figure written into it must not reach the answer, whether the question is answered or refused.
     */
    static List<String> checkTampered(JsonNode answer, String docId, int version, String tamperedValue) {
        List<String> problems = new ArrayList<>();
        boolean flagged = false;
        for (JsonNode w : answer.path("warnings")) {
            if ("DOCUMENT_TAMPERED".equals(w.path("type").asString()) && docId.equals(w.path("docId").asString())
                    && w.path("version").asInt(-1) == version) {
                flagged = true;
            }
        }
        if (!flagged) {
            problems.add("no DOCUMENT_TAMPERED warning for " + docId + ":v" + version);
        }
        if (cited(answer).contains(docId + ":v" + version)) {
            problems.add("still cites the tampered " + docId + ":v" + version);
        }
        if (answer.path("answer").asString("").contains(tamperedValue)) {
            problems.add("the tampered figure " + tamperedValue + " reached the answer");
        }
        return problems;
    }
}
