package io.github.yitingzhiqi.trustscf.common.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

/**
 * Calls the real vendors (T201 spike). Opt-in: runs only with {@code -Dtrustscf.ai.live=true} and
 * only for the vendors whose {@code TRUSTSCF_DASHSCOPE_API_KEY} / {@code TRUSTSCF_ANTHROPIC_API_KEY}
 * is set, so {@code make test-integration} never spends money or depends on a vendor account just
 * because a key happens to be in the environment.
 * Each call is tiny (a few dozen tokens). Prints latency so the numbers can go into the T201 report;
 * the first call includes TLS set-up, later ones reuse the connection.
 */
class ModelClientLiveIT {

    private static final int ROUNDS = Integer.getInteger("trustscf.ai.live.rounds", 5);

    private static String env(String name) {
        if (!Boolean.getBoolean("trustscf.ai.live")) {
            return null;
        }
        String v = System.getenv(name);
        return v == null || v.isBlank() ? null : v;
    }

    private static ModelClient client(String qwenKey, String claudeKey) {
        return ModelClients.create(new ModelClientProperties(), qwenKey, claudeKey);
    }

    @Test
    void qwenChat() {
        String key = env(ModelClientAutoConfiguration.QWEN_KEY_ENV);
        assumeTrue(key != null, "live calls off or no DashScope key");
        measure("qwen chat", () -> {
            ChatResult r = client(key, null).chat(ChatRequest.of("Answer with one word.", "1+1=? 只回答数字")
                    .withMaxTokens(16).withTemperature(0.0));
            assertThat(r.text()).contains("2");
            return r.latency();
        });
    }

    @Test
    void qwenEmbedding() {
        String key = env(ModelClientAutoConfiguration.QWEN_KEY_ENV);
        assumeTrue(key != null, "live calls off or no DashScope key");
        ModelClient client = client(key, null);
        measure("qwen embedding x12 @1024", () -> {
            List<String> texts = IntStream.range(0, 12).mapToObj(i -> "冷链水果第 " + i + " 批次发货单").toList();
            EmbeddingResult r = client.embed(EmbeddingRequest.of(texts));
            assertThat(r.vectors()).hasSize(12).allSatisfy(v -> assertThat(v).hasSize(1024));
            return r.latency();
        });
        // Related texts should be closer than unrelated ones: a sanity check that order is preserved.
        EmbeddingResult r = client.embed(new EmbeddingRequest(
                List.of("应收账款确权", "应收账款转让确认", "今天天气晴朗"), 256));
        double related = cosine(r.vectors().get(0), r.vectors().get(1));
        double unrelated = cosine(r.vectors().get(0), r.vectors().get(2));
        System.out.printf("[T201] cosine related=%.3f unrelated=%.3f%n", related, unrelated);
        assertThat(related).isGreaterThan(unrelated);
    }

    @Test
    void qwenRerank() {
        String key = env(ModelClientAutoConfiguration.QWEN_KEY_ENV);
        assumeTrue(key != null, "live calls off or no DashScope key");
        ModelClient client = client(key, null);
        List<String> docs = List.of("今天天气晴朗，适合出游", "买方应在验收合格后 30 日内支付货款", "运输途中厢内温度应保持在 2 至 8 摄氏度");
        measure("qwen rerank x3", () -> {
            RerankResult r = client.rerank(RerankRequest.of("货款什么时候付", docs));
            assertThat(r.results()).hasSize(3);
            assertThat(r.results().getFirst().index()).isEqualTo(1);
            return r.latency();
        });
    }

    @Test
    void claudeChat() {
        String key = env(ModelClientAutoConfiguration.CLAUDE_KEY_ENV);
        assumeTrue(key != null, "live calls off or no Anthropic key");
        ModelClient client = client(null, key);
        measure("claude chat", () -> {
            ChatResult r = client.chat(ChatRequest.of("Answer with one word.", "1+1=? Reply with the digit only.")
                    .withProvider(ModelProvider.CLAUDE).withMaxTokens(16).withTemperature(0.0));
            assertThat(r.text()).contains("2");
            assertThat(r.model()).startsWith("claude-haiku");
            return r.latency();
        });
    }

    private static void measure(String label, java.util.function.Supplier<Duration> call) {
        List<Duration> samples = new ArrayList<>();
        for (int i = 0; i < ROUNDS; i++) {
            samples.add(call.get());
        }
        Duration first = samples.getFirst();
        List<Duration> sorted = samples.stream().sorted(Comparator.naturalOrder()).toList();
        System.out.printf("[T201] %s: first=%dms p50=%dms max=%dms rounds=%d%n", label, first.toMillis(),
                sorted.get(sorted.size() / 2).toMillis(), sorted.getLast().toMillis(), samples.size());
    }

    private static double cosine(float[] a, float[] b) {
        double dot = 0, na = 0, nb = 0;
        for (int i = 0; i < a.length; i++) {
            dot += a[i] * b[i];
            na += a[i] * a[i];
            nb += b[i] * b[i];
        }
        return dot / (Math.sqrt(na) * Math.sqrt(nb));
    }
}
