package io.github.yitingzhiqi.trustscf.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.yitingzhiqi.trustscf.common.ai.ChatMessage;
import io.github.yitingzhiqi.trustscf.common.ai.ChatRequest;
import io.github.yitingzhiqi.trustscf.common.ai.ModelClient;
import io.github.yitingzhiqi.trustscf.common.ai.ModelClientException;
import io.github.yitingzhiqi.trustscf.common.ai.ModelProvider;
import io.github.yitingzhiqi.trustscf.common.ai.ToolChatRequest;
import io.github.yitingzhiqi.trustscf.common.ai.ToolChatResult;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Asks real models the questions of {@link ToolChoiceTask} with the server's real tool list, and reports how often
 * they pick the right tools (T627). Costs tokens: runs only through {@code make mcp-eval}.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@EnabledIfSystemProperty(named = "trustscf.ai.live", matches = "true")
@EnabledIfSystemProperty(named = "it.test", matches = "McpToolChoiceIT")
class McpToolChoiceIT {

    /** Says nothing about which tool to use: that is what the tool descriptions are measured on. */
    private static final String SYSTEM = "你是企业用户的助手，用中文简短回答。你可以调用下面这个服务提供的工具。\n\n服务说明：";
    private static final int MAX_TURNS = 10;
    private static final StubServices SERVICES = new StubServices();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        for (String service : new String[] {"scf-core", "iot-ingest", "reconcile", "ledger", "knowledge"}) {
            registry.add("trustscf.mcp." + service + ".base-url", SERVICES::url);
        }
    }

    @AfterAll
    static void stop() {
        SERVICES.close();
    }

    @LocalServerPort
    int port;

    @Autowired
    ModelClient models;

    @Test
    void evaluate() throws Exception {
        ToolChoiceWorld.install(SERVICES);
        List<ModelProvider> providers = Arrays.stream(option("models", "qwen").split(","))
                .map(name -> ModelProvider.valueOf(name.strip().toUpperCase(Locale.ROOT))).toList();
        List<String> only = Arrays.asList(option("tasks", "").split(","));
        int repeat = Integer.parseInt(option("repeat", "1"));
        List<ToolChoiceTask> tasks;
        try (var mcp = new McpTools(port, "BUYER-0001", "BUYER")) {
            tasks = ToolChoiceTask.load(mcp.tools().names()).stream().filter(t -> only.equals(List.of(""))
                    || only.contains(t.id()) || only.contains(t.category().name())).toList();
        }
        assertThat(tasks).as("selected tasks").isNotEmpty();

        List<Future<ToolChoiceReport.Run>> pending = new ArrayList<>();
        try (var executor = Executors.newFixedThreadPool(Integer.parseInt(option("concurrency", "8")))) {
            for (int repetition = 1; repetition <= repeat; repetition++) {
                for (ToolChoiceTask task : tasks) {
                    for (ModelProvider provider : providers) {
                        int attempt = repetition;
                        pending.add(executor.submit(() -> run(task, provider, attempt)));
                    }
                }
            }
        }
        List<ToolChoiceReport.Run> runs = new ArrayList<>();
        for (var run : pending) {
            runs.add(run.get());
        }
        ToolChoiceReport.write(Path.of(option("out", "target/mcp-eval")), runs);
    }

    private ToolChoiceReport.Run run(ToolChoiceTask task, ModelProvider provider, int attempt) {
        try (var mcp = new McpTools(port, task.caller(), task.role())) {
            var chat = new ChatRequest(provider, SYSTEM + mcp.instructions(),
                    List.of(ChatMessage.user(task.question())), null, null);
            ToolChatResult result = models.chatWithTools(new ToolChatRequest(chat, mcp.tools(), MAX_TURNS));
            return ToolChoiceReport.Run.of(task, provider, attempt, result);
        } catch (ModelClientException e) {
            return ToolChoiceReport.Run.failed(task, provider, attempt, e);
        }
    }

    /** Set by the Makefile as {@code -Dtrustscf.mcp-eval.<name>}; an unset one arrives empty. */
    private static String option(String name, String fallback) {
        String value = System.getProperty("trustscf.mcp-eval." + name, "");
        return value.isBlank() ? fallback : value;
    }
}
