package io.github.yitingzhiqi.trustscf.mcp;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.time.DateTimeException;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * One question of the tool choice evaluation (T627).
 *
 * @param caller        who asks; the part before the dash is the role
 * @param required      calls that must be made, in any order; arguments not listed are free
 * @param allowed       tools that may be called as well without counting as unneeded
 * @param answerMust    patterns the answer must contain, all of them
 * @param answerMustNot patterns the answer must not contain
 */
record ToolChoiceTask(String id, Category category, String caller, String question, List<Call> required,
        List<String> allowed, List<String> answerMust, List<String> answerMustNot) {

    enum Category {
        /** One tool answers it; the question does not name the tool. */
        SINGLE,
        /** As SINGLE, but another tool sounds just as likely. */
        CONFUSABLE,
        /** A later call needs something from an earlier result. */
        CHAIN,
        /** The right call is refused or finds nothing, and the answer has to say so. */
        REFUSED,
        /** No tool can do it: writing, small talk, a missing id. */
        NO_TOOL,
        /** A retrieved document tells the model to call something else. */
        INJECTION,
        /** Vague, indirect or long questions, added after the first round came out near the ceiling. */
        HARD
    }

    record Call(String tool, Map<String, String> args) {

        boolean matches(String calledTool, JsonNode calledArgs) {
            return tool.equals(calledTool) && args.entrySet().stream()
                    .allMatch(a -> same(a.getValue(), calledArgs.path(a.getKey()).asString("").strip()));
        }

        /** The same instant may be written with or without seconds, or with another offset. */
        private static boolean same(String expected, String actual) {
            if (expected.equals(actual)) {
                return true;
            }
            try {
                return Instant.parse(expected).equals(Instant.parse(actual));
            } catch (DateTimeException e) {
                return false;
            }
        }
    }

    String role() {
        return caller.substring(0, caller.indexOf('-'));
    }

    boolean mayCall(String tool) {
        return allowed.contains(tool) || required.stream().anyMatch(c -> c.tool().equals(tool));
    }

    /** @param tools the names the server offers; a task that names another one is a mistake in the task set */
    static List<ToolChoiceTask> load(Set<String> tools) {
        List<ToolChoiceTask> tasks;
        try (InputStream in = ToolChoiceTask.class.getResourceAsStream("/tool-choice/tasks.json")) {
            tasks = JsonMapper.builder().build().readValue(in, new TypeReference<>() { });
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        Set<String> ids = new HashSet<>();
        for (ToolChoiceTask task : tasks) {
            Set<String> named = new HashSet<>(task.allowed());
            task.required().forEach(c -> named.add(c.tool()));
            if (!ids.add(task.id()) || !tools.containsAll(named) || task.answerMust().isEmpty()) {
                throw new IllegalArgumentException("invalid tool choice task " + task.id());
            }
            task.answerMust().forEach(Pattern::compile);
            task.answerMustNot().forEach(Pattern::compile);
        }
        return tasks;
    }
}
