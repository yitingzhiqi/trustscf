package io.github.yitingzhiqi.trustscf.rageval;

import io.github.yitingzhiqi.trustscf.common.ai.ModelClient;
import io.github.yitingzhiqi.trustscf.common.ai.ModelClientProperties;
import io.github.yitingzhiqi.trustscf.common.ai.ModelClients;
import io.github.yitingzhiqi.trustscf.common.ai.ModelProvider;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;

/** Entry point: {@code make rag-eval ARGS="..."}. See tools/rag-eval/README.md. */
public final class RagEval {

    static final String OPENAI_KEY_ENV = "TRUSTSCF_OPENAI_API_KEY";
    static final String CLAUDE_KEY_ENV = "TRUSTSCF_ANTHROPIC_API_KEY";

    private static final JsonMapper JSON = JsonMapper.builder().enable(SerializationFeature.INDENT_OUTPUT).build();

    private RagEval() {
    }

    public static void main(String[] args) throws IOException {
        EvalConfig config;
        try {
            config = EvalConfig.parse(args);
        } catch (IllegalArgumentException e) {
            if (!"help".equals(e.getMessage())) {
                System.err.println(e.getMessage());
            }
            System.err.print(EvalConfig.USAGE);
            System.exit("help".equals(e.getMessage()) ? 0 : 2);
            return;
        }
        try {
            Judge judge = config.judge() == null || config.questionsOnly() ? null
                    : new Judge(judgeClient(config, System.getenv(OPENAI_KEY_ENV), System.getenv(CLAUDE_KEY_ENV)),
                            config.judge(), 8000);
            run(config, new KnowledgeClient(config.knowledgeUrl()), judge, System.out);
        } catch (IllegalStateException e) {
            System.err.println(e.getMessage());
            System.exit(1);
        }
    }

    /** A ModelClient wired for the judge only: no Qwen key, so it can never call the answering vendor. */
    static ModelClient judgeClient(EvalConfig config, String openAiKey, String claudeKey) {
        ModelClientProperties props = new ModelClientProperties();
        props.setDefaultChatProvider(config.judge());
        props.setTimeout(java.time.Duration.ofSeconds(180));
        if (config.judge() == ModelProvider.OPENAI) {
            require(openAiKey, OPENAI_KEY_ENV);
            if (config.judgeModel() != null) {
                props.getOpenai().setChatModel(config.judgeModel());
            }
            if (config.judgeEffort() != null) {
                props.getOpenai().setReasoningEffort(config.judgeEffort());
            }
            return ModelClients.create(props, null, null, openAiKey);
        }
        require(claudeKey, CLAUDE_KEY_ENV);
        if (config.judgeModel() != null) {
            props.getClaude().setChatModel(config.judgeModel());
        }
        return ModelClients.create(props, null, claudeKey, null);
    }

    private static void require(String key, String variable) {
        if (key == null || key.isBlank()) {
            throw new IllegalStateException("--judge needs " + variable + " in the environment");
        }
    }

    /** Builds the question set, runs it and writes the outputs; returns the results (empty for --questions-only). */
    static List<QuestionResult> run(EvalConfig config, KnowledgeClient knowledge, Judge judge, PrintStream out)
            throws IOException {
        if (!Files.isRegularFile(config.manifest())) {
            throw new IllegalStateException("manifest not found: " + config.manifest()
                    + " (run make doc-datagen first, see tools/rag-eval/README.md)");
        }
        JsonNode manifest = JSON.readTree(Files.readString(config.manifest(), StandardCharsets.UTF_8));
        List<EvalQuestion> questions = new ArrayList<>();
        if (config.set() != EvalConfig.QuestionSet.HARD) {
            questions.addAll(QuestionSetBuilder.build(manifest, QuestionSetBuilder.defaultUnanswerable()));
        }
        if (config.set() != EvalConfig.QuestionSet.BASE) {
            List<EvalQuestion> hard = QuestionSetBuilder.hard(manifest, QuestionSetBuilder.defaultHard());
            if (hard.isEmpty()) {
                String why = "the hard questions fit only the default doc-datagen data (seed 42, --revise 1)";
                if (config.set() == EvalConfig.QuestionSet.HARD) {
                    throw new IllegalStateException(why);
                }
                out.println("Skipped the hard set: " + why);
            }
            questions.addAll(hard);
        }
        Files.createDirectories(config.out());
        Files.writeString(config.out().resolve("questions.json"), JSON.writeValueAsString(questions),
                StandardCharsets.UTF_8);
        out.println("Built " + questions.size() + " questions from " + config.manifest());
        if (config.questionsOnly()) {
            return List.of();
        }

        List<QuestionResult> results = new Evaluator(knowledge, judge, config.topK())
                .run(questions, config.concurrency(), out);
        boolean judged = judge != null;
        Map<String, Object> summary = Report.summary(results, judged);
        List<Report.CalibrationRow> calibration = Report.calibrate(results, judged);
        String judgeModel = results.stream().filter(r -> r.judge() != null && r.judge().model() != null)
                .map(r -> r.judge().model()).findFirst().orElse(config.judgeModel());
        String header = "运行于 " + Instant.now() + "；题数 " + questions.size() + "；检索 top-k "
                + config.topK() + "；裁判 " + (judged ? config.judge() + " " + judgeModel : "无（只做规则判分）") + "。";
        Files.writeString(config.out().resolve("results.json"), JSON.writeValueAsString(results),
                StandardCharsets.UTF_8);
        Files.writeString(config.out().resolve("summary.json"),
                JSON.writeValueAsString(Map.of("summary", summary, "calibration", calibration)),
                StandardCharsets.UTF_8);
        Files.writeString(config.out().resolve("report.md"), Report.markdown(summary, results, calibration, header),
                StandardCharsets.UTF_8);
        out.println(JSON.writeValueAsString(summary));
        out.println("Wrote questions.json, results.json, summary.json and report.md to " + config.out());
        return results;
    }
}
