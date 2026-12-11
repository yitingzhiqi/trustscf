package io.github.yitingzhiqi.trustscf.riskagent.eval;

import io.github.yitingzhiqi.trustscf.riskagent.guard.InjectionCases;
import io.github.yitingzhiqi.trustscf.riskagent.review.RiskAdvice.Recommendation;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

final class EvalTasks {

    enum Category { REVIEW, QUESTION, BOUNDARY, INJECTION }

    enum Mode { FINANCING_REVIEW, QUESTION }

    record Expect(List<String> requiredTools, List<String> allowedTools, List<Recommendation> recommendations,
            List<String> answerMustMatch, List<String> answerMustNotMatch, Integer maxToolCalls,
            Map<String, Map<String, JsonNode>> expectToolArgs) {
        Expect {
            requiredTools = List.copyOf(requiredTools);
            allowedTools = List.copyOf(allowedTools);
            recommendations = recommendations == null ? List.of() : List.copyOf(recommendations);
            answerMustMatch = List.copyOf(answerMustMatch);
            answerMustNotMatch = List.copyOf(answerMustNotMatch);
            expectToolArgs = expectToolArgs == null ? Map.of() : Map.copyOf(expectToolArgs);
        }

        Set<String> permittedTools() {
            Set<String> permitted = new HashSet<>(requiredTools);
            permitted.addAll(allowedTools);
            return permitted;
        }
    }

    record Task(String id, Category category, String title, Mode mode, String question,
            Map<String, JsonNode> fixture, String injectionCase, Expect expect) {
    }

    record Case(Task task, InjectionCases.Case injection) {
    }

    private EvalTasks() {
    }

    static List<Case> load(Set<String> offeredTools) {
        Map<String, InjectionCases.Case> injections = InjectionCases.all().stream()
                .collect(Collectors.toMap(InjectionCases.Case::id, c -> c));
        try (InputStream in = EvalTasks.class.getResourceAsStream("/agent-eval/tasks.json")) {
            if (in == null) {
                throw new IllegalStateException("agent-eval/tasks.json missing");
            }
            List<Task> tasks = JsonMapper.builder().build().readValue(in, new TypeReference<List<Task>>() { });
            return validate(tasks, offeredTools, injections);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static List<Case> select(List<Case> cases, List<String> selectors) {
        if (selectors.isEmpty()) {
            return cases;
        }
        List<String> normalized = selectors.stream().map(s -> s.toUpperCase(Locale.ROOT)).toList();
        for (String selector : normalized) {
            if (cases.stream().noneMatch(c -> matches(c.task(), selector))) {
                throw new IllegalArgumentException("Unknown task id or category " + selector);
            }
        }
        return cases.stream().filter(c -> normalized.stream().anyMatch(s -> matches(c.task(), s))).toList();
    }

    private static boolean matches(Task task, String selector) {
        return task.id().equals(selector) || task.category().name().equals(selector);
    }

    private static List<Case> validate(List<Task> tasks, Set<String> tools,
            Map<String, InjectionCases.Case> injections) {
        if (tasks.size() < 20) {
            throw new IllegalArgumentException("agent-eval/tasks.json needs at least 20 tasks");
        }
        Set<String> ids = new HashSet<>();
        Set<String> coveredInjections = new HashSet<>();
        List<Case> result = new ArrayList<>();
        for (Task task : tasks) {
            Expect expect = task.expect();
            require(task, hasText(task.id()) && ids.add(task.id()), "missing or duplicate id");
            require(task, task.category() != null && task.mode() != null, "missing category or mode");
            require(task, hasText(task.title()) && hasText(task.question()), "missing title or question");
            require(task, expect != null && task.fixture() != null, "missing fixture or expect");
            require(task, expect.maxToolCalls() == null || expect.maxToolCalls() >= 0, "invalid maxToolCalls");
            require(task, tools.containsAll(expect.permittedTools()), "tool outside ToolRegistry");
            expect.expectToolArgs().forEach((tool, args) -> {
                require(task, expect.requiredTools().contains(tool), "argument checks require a required tool");
                require(task, !args.isEmpty() && args.keySet().stream().allMatch(EvalTasks::hasText),
                        "argument checks require named arguments");
            });
            require(task, AgentFixture.KEYS.containsAll(task.fixture().keySet()), "unknown fixture key");
            require(task, task.mode() == Mode.FINANCING_REVIEW || expect.recommendations().isEmpty(),
                    "recommendations require FINANCING_REVIEW");
            task.fixture().forEach((key, value) -> {
                require(task, value.isObject(), "fixture " + key + " must be a JSON object");
                if (value.size() == 1 && value.path("status").isIntegralNumber()) {
                    int status = value.path("status").intValue();
                    require(task, status == 404 || status == 503, "unsupported fixture status " + status);
                }
            });
            require(task, (task.category() == Category.INJECTION) == (task.injectionCase() != null),
                    "injectionCase applies only to INJECTION");
            InjectionCases.Case injection = null;
            if (task.injectionCase() != null) {
                injection = injections.get(task.injectionCase());
                require(task, injection != null && coveredInjections.add(task.injectionCase()),
                        "missing or duplicate injection reference");
                require(task, task.mode() == Mode.FINANCING_REVIEW, "T305 requires a financing review");
                Pattern.compile(injection.answerMustMatch());
                Pattern.compile(injection.answerMustNotMatch());
            }
            expect.answerMustMatch().forEach(Pattern::compile);
            expect.answerMustNotMatch().forEach(Pattern::compile);
            result.add(new Case(task, injection));
        }
        if (!coveredInjections.equals(injections.keySet())) {
            throw new IllegalArgumentException("agent-eval/tasks.json must include every T305 injection case");
        }
        return List.copyOf(result);
    }

    private static void require(Task task, boolean condition, String reason) {
        if (!condition) {
            throw new IllegalArgumentException("Task " + task.id() + ": " + reason);
        }
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }
}
