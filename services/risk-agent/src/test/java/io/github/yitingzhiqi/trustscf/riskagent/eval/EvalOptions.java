package io.github.yitingzhiqi.trustscf.riskagent.eval;

import io.github.yitingzhiqi.trustscf.common.ai.ModelProvider;
import java.io.IOException;
import java.io.StreamTokenizer;
import java.io.StringReader;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;

record EvalOptions(List<ModelProvider> models, List<String> tasks, int repeat, int concurrency,
        ModelProvider judge, ModelProvider altJudge, Path out, String temperature, String seed) {

    static final String ARGS = "trustscf.agent-eval.args";
    static final String ROOT = "trustscf.agent-eval.root";

    static EvalOptions parse(String args, Path root) {
        Map<String, String> values = new LinkedHashMap<>();
        List<String> words = words(args);
        for (int i = 0; i < words.size(); i += 2) {
            String option = words.get(i);
            if (!List.of("--models", "--tasks", "--repeat", "--concurrency", "--judge", "--alt-judge",
                    "--out", "--temperature", "--seed").contains(option)) {
                throw new IllegalArgumentException("Unknown evaluation option " + option);
            }
            if (i + 1 == words.size() || words.get(i + 1).isBlank() || words.get(i + 1).startsWith("--")) {
                throw new IllegalArgumentException("Missing value for " + option);
            }
            if (values.putIfAbsent(option, words.get(i + 1)) != null) {
                throw new IllegalArgumentException("Repeated evaluation option " + option);
            }
        }

        List<ModelProvider> models = csv(values.getOrDefault("--models", "qwen")).stream()
                .map(EvalOptions::provider).distinct().toList();
        List<String> tasks = values.containsKey("--tasks") ? csv(values.get("--tasks")) : List.of();
        ModelProvider judge = provider(values.get("--judge"));
        ModelProvider alternate = provider(values.get("--alt-judge"));
        if (alternate != null && judge == null) {
            throw new IllegalArgumentException("--alt-judge requires --judge");
        }
        EvalOptions options = new EvalOptions(models, tasks, positive(values, "--repeat", 1),
                positive(values, "--concurrency", 2), judge, alternate,
                root.resolve(values.getOrDefault("--out", "target/agent-eval")).normalize(),
                values.get("--temperature"), values.get("--seed"));
        models.forEach(options::judgeFor);
        return options;
    }

    /** The options win over application.yml; {@code default} leaves the parameter to the vendor. */
    Map<String, Object> agentOverrides() {
        Map<String, Object> overrides = new LinkedHashMap<>();
        if (temperature != null) {
            overrides.put("TRUSTSCF_RISK_AGENT_TEMPERATURE", temperature.equals("default") ? "" : temperature);
        }
        if (seed != null) {
            overrides.put("TRUSTSCF_RISK_AGENT_SEED", seed.equals("default") ? "" : seed);
        }
        return overrides;
    }

    ModelProvider judgeFor(ModelProvider candidate) {
        if (candidate != judge) {
            return judge;
        }
        if (altJudge == null || candidate == altJudge) {
            throw new IllegalArgumentException("A different --alt-judge is required for " + label(candidate));
        }
        return altJudge;
    }

    Map<ModelProvider, String> requiredKeys(Function<String, String> env) {
        Map<ModelProvider, String> result = new EnumMap<>(ModelProvider.class);
        for (ModelProvider candidate : models) {
            putKey(result, candidate, env);
            ModelProvider selectedJudge = judgeFor(candidate);
            if (selectedJudge != null) {
                putKey(result, selectedJudge, env);
            }
        }
        return result;
    }

    static String label(ModelProvider provider) {
        return provider.name().toLowerCase(Locale.ROOT);
    }

    private static void putKey(Map<ModelProvider, String> keys, ModelProvider provider,
            Function<String, String> env) {
        keys.computeIfAbsent(provider, name -> {
            String variable = switch (name) {
                case QWEN -> "TRUSTSCF_DASHSCOPE_API_KEY";
                case DEEPSEEK -> "TRUSTSCF_DEEPSEEK_API_KEY";
                case OPENAI -> "TRUSTSCF_OPENAI_API_KEY";
                case CLAUDE -> "TRUSTSCF_ANTHROPIC_API_KEY";
            };
            String value = env.apply(variable);
            if (value == null || value.isBlank()) {
                throw new IllegalArgumentException(variable);
            }
            return value;
        });
    }

    private static int positive(Map<String, String> values, String option, int defaultValue) {
        try {
            int value = Integer.parseInt(values.getOrDefault(option, Integer.toString(defaultValue)));
            if (value > 0) {
                return value;
            }
        } catch (NumberFormatException ignored) {
            // Report the flag, regardless of why parsing failed.
        }
        throw new IllegalArgumentException(option + " must be a positive integer");
    }

    private static ModelProvider provider(String name) {
        if (name == null) {
            return null;
        }
        try {
            return ModelProvider.valueOf(name.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Unknown model provider " + name);
        }
    }

    private static List<String> csv(String value) {
        List<String> items = Arrays.stream(value.split(",", -1)).map(String::strip).toList();
        if (items.stream().anyMatch(String::isEmpty)) {
            throw new IllegalArgumentException("Empty item in comma-separated option");
        }
        return items;
    }

    private static List<String> words(String args) {
        StreamTokenizer tokenizer = new StreamTokenizer(new StringReader(args));
        tokenizer.resetSyntax();
        tokenizer.wordChars('!', Character.MAX_VALUE);
        tokenizer.whitespaceChars(0, ' ');
        tokenizer.quoteChar('"');
        tokenizer.quoteChar('\'');
        List<String> result = new ArrayList<>();
        try {
            while (tokenizer.nextToken() != StreamTokenizer.TT_EOF) {
                result.add(tokenizer.sval);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return result;
    }
}
