package io.github.yitingzhiqi.trustscf.rageval;

import io.github.yitingzhiqi.trustscf.common.ai.ModelProvider;
import java.net.URI;
import java.nio.file.Path;
import java.util.Locale;

/**
 * Command-line options. Without {@code --judge} only the rule checks run and no model outside knowledge is called.
 *
 * @param judge null for rules only; never QWEN, which writes the answers being judged
 * @param judgeModel null for the common-ai default of that provider
 * @param set which questions to run
 * @param questionsOnly write {@code questions.json} and stop, without calling knowledge
 */
public record EvalConfig(Path manifest, URI knowledgeUrl, int topK, int concurrency, Path out, ModelProvider judge,
        String judgeModel, String judgeEffort, boolean questionsOnly, QuestionSet set) {

    /** Which questions to run: the template set, the hand-written hard set, or both. */
    public enum QuestionSet {
        BASE, HARD, ALL
    }

    public static final String USAGE = """
            Usage: java -jar rag-eval.jar [options]
              --manifest FILE      doc-datagen manifest.json (default target/doc-datagen/manifest.json)
              --knowledge-url URL  knowledge base URL (default http://localhost:8083)
              --top-k N            search hits inspected for recall and route ranks, 1..20 (default 20)
              --concurrency N      questions in flight, 1..16 (default 4)
              --out DIR            where results.json, summary.json and report.md go (default target/rag-eval)
              --judge PROVIDER     also grade with a model: openai or claude (default none: rules only)
              --judge-model NAME   judge model (default gpt-5.5 for openai, claude-haiku-5-5 for claude)
              --judge-effort LVL   OpenAI reasoning effort: none, minimal, low, medium, high, xhigh (default medium)
              --set NAME           base (template questions), hard (hand-written, default data only) or all (default)
              --questions-only     write questions.json and stop, without calling knowledge
            """;

    public EvalConfig {
        require(topK >= 1 && topK <= 20, "--top-k must be 1..20 (knowledge's max-top-k)");
        require(concurrency >= 1 && concurrency <= 16, "--concurrency must be 1..16");
        require(judge != ModelProvider.QWEN, "--judge qwen would grade Qwen's own answers; use openai or claude");
    }

    public static EvalConfig parse(String[] args) {
        Path manifest = Path.of("target", "doc-datagen", "manifest.json");
        URI knowledge = URI.create("http://localhost:8083");
        int topK = 20;
        int concurrency = 4;
        Path out = Path.of("target", "rag-eval");
        ModelProvider judge = null;
        String judgeModel = null;
        String judgeEffort = null;
        boolean questionsOnly = false;
        QuestionSet set = QuestionSet.ALL;
        for (int i = 0; i < args.length; i++) {
            String option = args[i];
            if (option.equals("--help") || option.equals("-h")) {
                throw new IllegalArgumentException("help");
            }
            if (option.equals("--questions-only")) {
                questionsOnly = true;
                continue;
            }
            require(i + 1 < args.length, option + " needs a value");
            String value = args[++i];
            try {
                switch (option) {
                    case "--manifest" -> manifest = Path.of(value);
                    case "--knowledge-url" -> knowledge = URI.create(value.replaceAll("/+$", ""));
                    case "--top-k" -> topK = Integer.parseInt(value);
                    case "--concurrency" -> concurrency = Integer.parseInt(value);
                    case "--out" -> out = Path.of(value);
                    case "--judge" -> judge = ModelProvider.valueOf(value.toUpperCase(Locale.ROOT));
                    case "--judge-model" -> judgeModel = value;
                    case "--judge-effort" -> judgeEffort = value;
                    case "--set" -> set = QuestionSet.valueOf(value.toUpperCase(Locale.ROOT));
                    default -> throw new IllegalArgumentException("Unknown option " + option);
                }
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException(option + " needs a number, got " + value);
            } catch (IllegalArgumentException e) {
                if (e.getMessage() != null && e.getMessage().startsWith("Unknown option")) {
                    throw e;
                }
                throw new IllegalArgumentException("bad value for " + option + ": " + value);
            }
        }
        return new EvalConfig(manifest, knowledge, topK, concurrency, out, judge, judgeModel, judgeEffort,
                questionsOnly, set);
    }

    private static void require(boolean ok, String message) {
        if (!ok) {
            throw new IllegalArgumentException(message);
        }
    }
}
