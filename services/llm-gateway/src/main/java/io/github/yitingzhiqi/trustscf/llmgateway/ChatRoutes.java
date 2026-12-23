package io.github.yitingzhiqi.trustscf.llmgateway;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import tools.jackson.databind.node.ObjectNode;

final class ChatRoutes {

    static final String CHAT = "/chat/completions";
    static final String EMBEDDINGS = "/embeddings";
    static final String RERANK = "/reranks";
    static final Pattern CALLER_ID = Pattern.compile("[A-Za-z0-9:._-]{1,64}");

    private final List<Rule> rules;
    private final boolean enabled;
    private final ModelTarget rerankFallback;

    ChatRoutes(GatewayProperties properties) {
        enabled = properties.routesEnabled();
        List<Rule> configured = new ArrayList<>();
        for (int index = 0; index < properties.routes().size(); index++) {
            try {
                configured.add(compile(properties.routes().get(index)));
            } catch (IllegalArgumentException error) {
                throw new IllegalArgumentException("trustscf.llm-gateway.routes[" + index + "]: "
                        + error.getMessage(), error);
            }
        }
        rules = List.copyOf(configured);
        try {
            rerankFallback = properties.rerank().fallback() == null ? null
                    : parse(properties.rerank().fallback(), "fallback", false);
        } catch (IllegalArgumentException error) {
            throw new IllegalArgumentException("trustscf.llm-gateway.rerank: " + error.getMessage(), error);
        }
    }

    /**
     * The models to try, in order. Never more than one for embeddings: vectors of another model would land in the
     * wrong vector space, so only the caller can switch (ADR-0047).
     */
    List<ModelTarget> targets(String endpoint, String caller, ModelTarget requested) {
        if (enabled && RERANK.equals(endpoint) && rerankFallback != null) {
            return List.of(requested, rerankFallback);
        }
        if (enabled && CHAT.equals(endpoint)) {
            for (Rule rule : rules) {
                if (rule.matches(caller, requested)) {
                    var targets = new LinkedHashSet<ModelTarget>();
                    targets.add(rule.primary() == null ? requested : rule.primary());
                    targets.addAll(rule.fallbacks());
                    return List.copyOf(targets);
                }
            }
        }
        return List.of(requested);
    }

    Set<ProviderPair> fallbackPairs() {
        Set<ProviderPair> pairs = new LinkedHashSet<>();
        if (!enabled) {
            return pairs;
        }
        if (rerankFallback != null) {
            pairs.add(new ProviderPair(ModelTarget.QWEN, rerankFallback.provider()));
        }
        for (Rule rule : rules) {
            if (rule.primary() != null) {
                addFallbackPairs(pairs, rule.primary(), rule.fallbacks());
            } else if (rule.pattern() == null) {
                for (String provider : ModelTarget.PROVIDERS) {
                    addFallbackPairs(pairs, new ModelTarget(provider, ""), rule.fallbacks());
                }
                // A requested model can equal one of the explicit fallback targets.
                for (ModelTarget target : rule.fallbacks()) {
                    addFallbackPairs(pairs, target, rule.fallbacks());
                }
            } else {
                addFallbackPairs(pairs, rule.pattern(), rule.fallbacks());
                if (rule.pattern().model().equals("*")) {
                    rule.fallbacks().stream().filter(target -> rule.matchesModel(target))
                            .forEach(target -> addFallbackPairs(pairs, target, rule.fallbacks()));
                }
            }
        }
        return pairs;
    }

    private static void addFallbackPairs(Set<ProviderPair> pairs, ModelTarget primary, List<ModelTarget> fallbacks) {
        var targets = new LinkedHashSet<ModelTarget>();
        targets.add(primary);
        targets.addAll(fallbacks);
        String from = null;
        for (ModelTarget target : targets) {
            if (from != null) {
                pairs.add(new ProviderPair(from, target.provider()));
            }
            from = target.provider();
        }
    }

    record ProviderPair(String from, String to) {
    }

    static ObjectNode rewrite(ObjectNode original, ModelTarget requested, ModelTarget target) {
        ObjectNode body = original.deepCopy();
        body.put("model", target.model());
        if (requested.provider().equals(target.provider())) {
            return body;
        }
        body.remove(List.of("enable_thinking", "thinking", "reasoning_effort", "seed"));
        if (target.provider().equals("openai")) {
            // Without reasoning_effort the model reasons, and then accepts only its default sampling (ADR-0035).
            body.remove(List.of("temperature", "top_p"));
            var limit = body.remove("max_tokens");
            if (limit != null) {
                body.set("max_completion_tokens", limit);
            }
        } else if (!body.has("max_tokens") && body.has("max_completion_tokens")) {
            body.set("max_tokens", body.remove("max_completion_tokens"));
        }
        switch (target.provider()) {
            case "qwen" -> body.put("enable_thinking", false);
            case "deepseek" -> body.putObject("thinking").put("type", "disabled");
            default -> { }
        }
        return body;
    }

    private static Rule compile(GatewayProperties.Route route) {
        if (route == null) {
            throw new IllegalArgumentException("rule must be present");
        }
        List<String> callers = route.callers() == null ? List.of() : route.callers();
        if (callers.stream().anyMatch(caller -> caller == null || !CALLER_ID.matcher(caller).matches())) {
            throw new IllegalArgumentException("callers must be valid X-Caller-Id values");
        }
        ModelTarget pattern = "*".equals(route.model()) ? null : parse(route.model(), "model", true);
        ModelTarget primary = route.primary() == null ? null : parse(route.primary(), "primary", false);
        List<String> names = route.fallbacks() == null ? List.of() : route.fallbacks();
        if (names.size() > 2) {
            throw new IllegalArgumentException("at most three targets including the primary are allowed");
        }
        List<ModelTarget> fallbacks = names.stream().map(name -> parse(name, "fallbacks", false)).toList();
        return new Rule(Set.copyOf(callers), pattern, primary, fallbacks);
    }

    private static ModelTarget parse(String value, String field, boolean pattern) {
        ModelTarget target = ModelTarget.parse(value);
        if (target == null || target.model().chars().anyMatch(Character::isWhitespace)
                || (target.model().contains("*") && !(pattern && target.model().equals("*")))) {
            throw new IllegalArgumentException(field + " has an invalid model format");
        }
        if (!target.supported()) {
            throw new IllegalArgumentException(field + " has an unsupported provider");
        }
        return target;
    }

    private record Rule(Set<String> callers, ModelTarget pattern, ModelTarget primary, List<ModelTarget> fallbacks) {
        boolean matches(String caller, ModelTarget requested) {
            return (callers.isEmpty() || callers.contains(caller)) && matchesModel(requested);
        }

        private boolean matchesModel(ModelTarget requested) {
            return pattern == null || (pattern.provider().equals(requested.provider())
                    && (pattern.model().equals("*") || pattern.model().equals(requested.model())));
        }
    }
}
