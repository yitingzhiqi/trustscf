package io.github.yitingzhiqi.trustscf.riskagent.review;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.MissingNode;

/** Reads tool results of a run as JSON; text that is not JSON reads as a missing node. */
final class ToolResults {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private ToolResults() {
    }

    static JsonNode json(String text) {
        try {
            JsonNode node = JSON.readTree(text);
            return node == null ? MissingNode.getInstance() : node;
        } catch (JacksonException e) {
            return MissingNode.getInstance();
        }
    }

    /** The result itself, taken out of the envelope the injection guard puts around a suspicious one. */
    static JsonNode data(String text) {
        JsonNode node = json(text);
        return node.has("securityNotice") && node.has("data") ? node.path("data") : node;
    }

    static BigDecimal decimal(JsonNode node) {
        try {
            return node.isNumber() || node.isString() ? new BigDecimal(node.asString().trim()) : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** Every string value anywhere in the node, decoded: a line break is one character, not {@code \n}. */
    static List<String> strings(JsonNode node) {
        List<String> strings = new ArrayList<>();
        collect(node, strings);
        return strings;
    }

    private static void collect(JsonNode node, List<String> strings) {
        if (node.isString()) {
            strings.add(node.asString());
        } else {
            node.forEach(child -> collect(child, strings));
        }
    }
}
