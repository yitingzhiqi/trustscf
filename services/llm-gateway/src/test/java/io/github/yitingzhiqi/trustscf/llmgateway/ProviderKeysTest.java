package io.github.yitingzhiqi.trustscf.llmgateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Configuration;
import org.springframework.util.unit.DataSize;
import tools.jackson.databind.node.ObjectNode;

@ExtendWith(OutputCaptureExtension.class)
class ProviderKeysTest {

    private static final String ENV = "synthetic-env-key";
    private static final String OLD = "synthetic-old-key";
    private static final String NEW = "synthetic-new-key";

    @TempDir
    Path directory;

    @Test
    void nextAttemptUsesTheReplacedFileWithoutRestart(CapturedOutput output) throws IOException {
        write(OLD + "\n");
        try (var upstream = new FakeUpstream(request -> FakeUpstream.Reply.json(200, "{}"))) {
            var proxy = new ProxyService(properties(upstream.url(""), directory));
            try {
                call(proxy);
                write(NEW + "\n");
                call(proxy);
            } finally {
                proxy.closeTransport();
            }
            assertThat(upstream.requests()).extracting(FakeUpstream.Request::authorization)
                    .containsExactly("Bearer " + OLD, "Bearer " + NEW);
        }
        assertThat(output).contains(ProviderKeys.fingerprint(OLD), ProviderKeys.fingerprint(NEW))
                .doesNotContain(OLD, NEW);
    }

    @Test
    void environmentKeyAppliesUntilTheFileExists() throws IOException {
        var keys = new ProviderKeys(properties("http://127.0.0.1:1", directory));
        assertThat(keys.current("qwen")).isEqualTo(ENV);
        write("");
        assertThat(keys.current("qwen")).isEqualTo(ENV);
        write(NEW);
        assertThat(keys.current("qwen")).isEqualTo(NEW);
        assertThat(keys.current("deepseek")).isNull();
    }

    @Test
    void withoutADirectoryOnlyTheEnvironmentKeyCounts() {
        assertThat(new ProviderKeys(properties("http://127.0.0.1:1", null)).current("qwen")).isEqualTo(ENV);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " \n", "two words", "line\nbreak", "non-ascii-\u5bc6", "MISSING", "TOO_LONG", "DIRECTORY"})
    void aBadFileKeepsTheLastGoodKeyAndRecovers(String content, CapturedOutput output) throws IOException {
        write(OLD);
        var keys = new ProviderKeys(properties("http://127.0.0.1:1", directory));
        Path file = file();
        switch (content) {
            case "MISSING" -> Files.delete(file);
            case "TOO_LONG" -> write("k".repeat(5000));
            case "DIRECTORY" -> {
                Files.delete(file);
                Files.createDirectory(file);
            }
            default -> write(content);
        }
        assertThat(keys.current("qwen")).isEqualTo(OLD);
        assertThat(keys.current("qwen")).isEqualTo(OLD);
        // One warning per problem, not one per request.
        assertThat(output.getAll().split("Provider key file ignored", -1)).hasSize(2);

        Files.deleteIfExists(file);
        write(NEW);
        assertThat(keys.current("qwen")).isEqualTo(NEW);
    }

    @Test
    void misconfigurationFailsStartupWithoutPrintingTheKey() throws IOException {
        var missing = properties("http://127.0.0.1:1", directory.resolve("typo"));
        assertThatThrownBy(() -> new ProviderKeys(missing)).hasMessageContaining("is not a directory");
        write("synthetic secret");
        var malformed = properties("http://127.0.0.1:1", directory);
        assertThatThrownBy(() -> new ProviderKeys(malformed)).hasMessageContaining("malformed")
                .hasMessageNotContaining("synthetic secret");
    }

    @Test
    void bindsTheDirectoryAndTreatsAnUnsetVariableAsOff() {
        var runner = new ApplicationContextRunner()
                .withInitializer(new ConfigDataApplicationContextInitializer())
                .withUserConfiguration(Binding.class);
        runner.withPropertyValues("TRUSTSCF_LLM_GATEWAY_KEY_DIRECTORY=").run(context ->
                assertThat(new ProviderKeys(context.getBean(GatewayProperties.class))).isNotNull());
        runner.withPropertyValues("TRUSTSCF_LLM_GATEWAY_KEY_DIRECTORY=" + directory).run(context ->
                assertThat(context.getBean(GatewayProperties.class).keyDirectory()).isEqualTo(directory));
    }

    private Path file() {
        return directory.resolve("TRUSTSCF_DASHSCOPE_API_KEY");
    }

    private void write(String content) throws IOException {
        Path next = Files.writeString(directory.resolve(".next"), content);
        Files.move(next, file(), StandardCopyOption.REPLACE_EXISTING);
    }

    private static void call(ProxyService proxy) {
        ObjectNode body = (ObjectNode) FakeUpstream.JSON.readTree("{\"model\":\"qwen/a\",\"messages\":[]}");
        proxy.route(ChatRoutes.CHAT, "key-test", new ModelTarget("qwen", "a"), body, FakeUpstream.JSON);
    }

    private static GatewayProperties properties(String url, Path directory) {
        var none = new GatewayProperties.Provider(url, null, null);
        return new GatewayProperties(Duration.ofSeconds(1), Duration.ofSeconds(1), DataSize.ofKilobytes(2),
                DataSize.ofKilobytes(1), new GatewayProperties.Provider(url, null, ENV), none, none, true, List.of(),
                new GatewayProperties.CircuitBreakerSettings(20, 10, 50, Duration.ofSeconds(30), 3), directory);
    }

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(GatewayProperties.class)
    static class Binding {
    }
}
