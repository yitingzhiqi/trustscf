package io.github.yitingzhiqi.trustscf.p4demo;

import io.github.yitingzhiqi.trustscf.common.ai.ChatRequest;
import io.github.yitingzhiqi.trustscf.common.ai.EmbeddingRequest;
import io.github.yitingzhiqi.trustscf.common.ai.ModelClient;
import io.github.yitingzhiqi.trustscf.common.ai.ModelClientAutoConfiguration;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

public final class P4Demo {

    static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String QWEN = "qwen/qwen-plus";
    private static final String EMBEDDING = "qwen/text-embedding-v4";
    private static final String RERANK = "qwen/qwen3-rerank";
    private static final String OPENAI = "openai/gpt-5.5";
    private static final String CHAT = "/v1/chat/completions";
    private static final String EMBEDDINGS = "/v1/embeddings";
    private static final String RERANKS = "/v1/reranks";
    private static final String CACHE = "X-Gateway-Cache";
    private static final String ATTEMPTS = "X-Gateway-Attempts";
    private static final String SERVED = "X-Gateway-Served-Model";
    private static final int BREAKER_WINDOW = 4;
    private static final int FALLBACK_CALLS = 20;
    private static final int SAMPLES = 5;
    private static final URI QWEN_DIRECT =
            URI.create("https://dashscope.aliyuncs.com/compatible-mode/v1/chat/completions");

    private final P4Config config;
    private final HttpClient http;
    private final LocalDate startDate = LocalDate.now(ZoneOffset.UTC);
    private final Map<String, Integer> expectedRequests = new LinkedHashMap<>();
    private String stage = "0";
    private int qwenGatewayCalls;

    private P4Demo(P4Config config, HttpClient http) {
        this.config = config;
        this.http = http;
    }

    public static void main(String[] args) {
        P4Config config;
        try {
            config = P4Config.parse(args, System.getenv());
        } catch (IllegalArgumentException e) {
            System.err.println("[0] " + e.getMessage());
            System.exit(1);
            return;
        }
        try (var http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build()) {
            new P4Demo(config, http).run();
        } catch (DemoFailure e) {
            System.err.println(e.getMessage());
            System.exit(1);
        }
    }

    private void run() {
        try {
            stage = "A";
            forwarding();
            stage = "B";
            fallback();
            stage = "C";
            limit();
            stage = "D";
            redaction();
            stage = "E";
            modelClient();
            stage = "F";
            openAi();
            stage = "G";
            latency();
            stage = "H";
            billing();
        } catch (DemoFailure e) {
            throw e;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new DemoFailure(stage, "interrupted");
        } catch (Exception e) {
            // Exception messages from clients may embed an upstream body, request content or credentials.
            throw new DemoFailure(stage, e.getClass().getSimpleName());
        }
    }

    private void forwarding() throws IOException, InterruptedException {
        String caller = "demo-app";
        ObjectNode chat = chat(QWEN, "A: Say hello briefly.", 0);
        Reply miss = gateway(caller, CHAT, chat, false);
        miss.header(stage, CACHE, "miss");
        miss.header(stage, SERVED, QWEN);
        miss.header(stage, ATTEMPTS, "1");
        Reply hit = gateway(caller, CHAT, chat, false);
        hit.header(stage, CACHE, "hit");
        hit.header(stage, ATTEMPTS, "0");
        check(stage, Arrays.equals(miss.body(), hit.body()), "chat cache must return identical bytes");
        gateway(caller, CHAT, chat, true).header(stage, CACHE, "bypass");

        ObjectNode embedding = embedding("A: cache a vector");
        Reply embeddingMiss = gateway(caller, EMBEDDINGS, embedding, false);
        Reply embeddingHit = gateway(caller, EMBEDDINGS, embedding, false);
        embeddingHit.header(stage, CACHE, "hit");
        ObjectNode rank = JSON.createObjectNode().put("model", RERANK).put("query", "A: cold-chain fruit").put("top_n", 1);
        rank.putArray("documents").add("refrigerated apples").add("office equipment");
        Reply rerankMiss = gateway(caller, RERANKS, rank, false);
        Reply rerankHit = gateway(caller, RERANKS, rank, false);
        rerankHit.header(stage, CACHE, "hit");
        System.out.printf("[A] PASS cache miss/hit ms: chat %d/%d, embedding %d/%d, rerank %d/%d; no-cache bypass%n",
                miss.millis(), hit.millis(), embeddingMiss.millis(), embeddingHit.millis(),
                rerankMiss.millis(), rerankHit.millis());
    }

    private void fallback() throws IOException, InterruptedException {
        // Request a different model so H can distinguish requested-model pricing from served-model pricing.
        ObjectNode request = chat("qwen/qwen-turbo", "B: Say backup briefly.", 0);
        for (int i = 0; i < FALLBACK_CALLS; i++) {
            Reply reply = gateway("demo-fallback", CHAT, request, false);
            reply.header(stage, SERVED, QWEN);
            reply.header(stage, ATTEMPTS, i < BREAKER_WINDOW ? "2" : "1");
            check(stage, !"hit".equals(reply.header(CACHE)), "fallback response must not hit cache");
        }
        System.out.printf("[B] PASS Qwen served %d requests; Attempts 2 for %d, then 1 for %d; no cache hits%n",
                FALLBACK_CALLS, BREAKER_WINDOW, FALLBACK_CALLS - BREAKER_WINDOW);
    }

    private void limit() throws IOException, InterruptedException {
        // Fixed Redis minute windows. Start early enough that a normal embedding call
        // and three quick repeats fit in the same window.
        long secondsInMinute = Math.floorMod(Instant.now().getEpochSecond(), 60);
        if (secondsInMinute > 15) {
            Thread.sleep(Duration.ofSeconds(61 - secondsInMinute));
        }
        ObjectNode request = embedding("C: limit");
        for (int i = 0; i < 3; i++) {
            gateway("demo-limited", EMBEDDINGS, request, false);
        }
        Reply rejected = post(config.gateway().resolve(EMBEDDINGS), "demo-limited", request, false);
        rejected.status(stage, 429);
        check(stage, "rate_limited".equals(rejected.json().path("error").path("code").asString()),
                "fourth request must have code rate_limited");
        check(stage, rejected.header("Retry-After").matches("[1-9][0-9]*"), "429 must carry Retry-After");
        System.out.printf("[C] PASS 200/200/200/429 rate_limited; Retry-After=%s (billing checked in H)%n",
                rejected.header("Retry-After"));
    }

    private void redaction() throws IOException, InterruptedException {
        List<String> originals = P4Redaction.syntheticValues();
        Files.write(config.work().resolve("pii-patterns"), originals);
        Reply reply = gateway("demo-pii", CHAT, chat(QWEN, "D: Repeat exactly: " + String.join(" / ", originals), 0.2), false);
        reply.header(stage, "X-Gateway-Redactions", "4");
        var log = config.work().resolve("gateway.log");
        for (int i = 0; i < 50; i++) {
            try (var lines = Files.lines(log)) {
                if (lines.anyMatch(P4Redaction::hasFourTypes)) {
                    String answer = reply.json().at("/choices/0/message/content").asString("");
                    for (String original : originals) {
                        answer = answer.replace(original, "[redacted]");
                    }
                    System.out.println("[D] PASS header=4 and all four log counts=1; masked reply: " + answer);
                    return;
                }
            }
            Thread.sleep(100);
        }
        throw new DemoFailure(stage, "expected request INFO with PHONE, ID_CARD, BANK_CARD, EMAIL each equal to 1");
    }

    private void modelClient() {
        try (var context = new AnnotationConfigApplicationContext(ModelClientAutoConfiguration.class)) {
            ModelClient client = context.getBean(ModelClient.class);
            var result = client.chat(ChatRequest.of("E: Say gateway briefly.").withMaxTokens(32).withTemperature(0.2));
            check(stage, result.text() != null && !result.text().isBlank(), "ModelClient chat returned no text");
            expectedRequests.merge("demo-modelclient", 1, Integer::sum);
            var vectors = client.embed(new EmbeddingRequest(List.of("E: business vector"), 64));
            check(stage, vectors.vectors().size() == 1 && vectors.vectors().getFirst().length > 0,
                    "ModelClient must return a vector");
            expectedRequests.merge("demo-modelclient", 1, Integer::sum);
            qwenGatewayCalls += 2;
            System.out.println("[E] PASS ModelClient chat and embedding via gateway environment variables; reply: "
                    + result.text());
        }
    }

    private void openAi() throws IOException, InterruptedException {
        if (!config.openAi()) {
            System.out.println("SKIP F: TRUSTSCF_OPENAI_API_KEY is absent");
            return;
        }
        ObjectNode request = JSON.createObjectNode().put("model", OPENAI).put("reasoning_effort", "low")
                .put("max_completion_tokens", 256);
        request.putArray("messages").addObject().put("role", "user").put("content", "F: Use the lookup tool.");
        ObjectNode function = request.putArray("tools").addObject().put("type", "function").putObject("function");
        function.put("name", "lookup").put("description", "Look up a demo item");
        function.putObject("parameters").put("type", "object").putObject("properties");
        ObjectNode choice = request.putObject("tool_choice").put("type", "function");
        choice.putObject("function").put("name", "lookup");
        Reply reply = gateway("demo-openai", CHAT, request, false);
        JsonNode message = reply.json().at("/choices/0/message");
        check(stage, message.isObject() && (!message.path("tool_calls").isEmpty()
                || !message.path("content").asString("").isBlank()), "OpenAI-compatible tool call or text is required");
        System.out.println("[F] PASS OpenAI-compatible message with tool call or text (USD checked in H)");
    }

    private void latency() throws IOException, InterruptedException {
        ObjectNode throughGateway = chat(QWEN, "G: Answer OK.", 0.2);
        ObjectNode direct = throughGateway.deepCopy().put("model", "qwen-plus");
        long[] proxied = new long[SAMPLES];
        long[] upstream = new long[SAMPLES];
        for (int i = 0; i < SAMPLES; i++) {
            proxied[i] = gateway("demo-latency", CHAT, throughGateway, false).millis();
            Reply response = post(QWEN_DIRECT, null, direct, false);
            response.status(stage + " direct Qwen", 200);
            upstream[i] = response.millis();
        }
        System.out.printf("[G] PASS %d samples each, median/p90 ms: gateway %d/%d, direct %d/%d%n",
                SAMPLES, percentile(proxied, 50), percentile(proxied, 90),
                percentile(upstream, 50), percentile(upstream, 90));
    }

    private void billing() throws IOException, InterruptedException {
        String path = "/v1/usage?from=" + startDate + "&to=" + LocalDate.now(ZoneOffset.UTC);
        int expected = expectedRequests.values().stream().mapToInt(Integer::intValue).sum();
        JsonNode usage = null;
        // Billing writes are asynchronous. Wait for the expected number of persisted requests.
        for (int i = 0; i < 50; i++) {
            Reply reply = get("demo-admin", path);
            reply.status(stage, 200);
            usage = reply.json();
            if (P4Usage.requests(usage.path("items")) >= expected) {
                break;
            }
            Thread.sleep(200);
        }
        P4Usage.verify(usage, expectedRequests);
        get("demo-app", path + "&callerId=demo-fallback").status(stage, 403);
        System.out.printf("[H] PASS %d billed gateway requests; rate-limited request absent; cross-caller 403%n", expected);
        System.out.print(P4Usage.format(usage));
        System.out.printf("Upstream calls observed: Qwen %d (including %d direct), failed DeepSeek %d, OpenAI %d%n",
                qwenGatewayCalls + SAMPLES, SAMPLES, BREAKER_WINDOW, config.openAi() ? 1 : 0);
    }

    private Reply gateway(String caller, String path, ObjectNode request, boolean noCache)
            throws IOException, InterruptedException {
        Reply reply = post(config.gateway().resolve(path), caller, request, noCache);
        reply.status(stage + " " + path, 200);
        expectedRequests.merge(caller, 1, Integer::sum);
        if (reply.header(SERVED).startsWith("qwen/") && reply.header(ATTEMPTS).matches("[1-9][0-9]*")) {
            qwenGatewayCalls++;
        }
        return reply;
    }

    private Reply post(URI uri, String caller, ObjectNode body, boolean noCache) throws IOException, InterruptedException {
        var request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(150))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(JSON.writeValueAsBytes(body)));
        if (caller == null) {
            request.header("Authorization", "Bearer " + config.qwenKey());
        } else {
            request.header("X-Caller-Id", caller);
        }
        if (noCache) {
            request.header("Cache-Control", "no-cache");
        }
        return send(request.build());
    }

    private Reply get(String caller, String path) throws IOException, InterruptedException {
        return send(HttpRequest.newBuilder(config.gateway().resolve(path)).timeout(Duration.ofSeconds(10))
                .header("X-Caller-Id", caller).GET().build());
    }

    private Reply send(HttpRequest request) throws IOException, InterruptedException {
        long start = System.nanoTime();
        var response = http.send(request, HttpResponse.BodyHandlers.ofByteArray());
        return new Reply(response, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
    }

    private static ObjectNode chat(String model, String prompt, double temperature) {
        ObjectNode node = JSON.createObjectNode().put("model", model).put("temperature", temperature).put("max_tokens", 64);
        node.putArray("messages").addObject().put("role", "user").put("content", prompt);
        return node;
    }

    private static ObjectNode embedding(String input) {
        var request = JSON.createObjectNode().put("model", EMBEDDING).put("dimensions", 64);
        request.putArray("input").add(input);
        return request;
    }

    static long percentile(long[] samples, int percentile) {
        long[] ordered = samples.clone();
        Arrays.sort(ordered);
        return ordered[(int) Math.ceil(percentile * ordered.length / 100.0) - 1];
    }

    static void check(String stage, boolean condition, String assertion) {
        if (!condition) {
            throw new DemoFailure(stage, assertion);
        }
    }

    private record Reply(HttpResponse<byte[]> response, long millis) {
        byte[] body() {
            return response.body();
        }

        JsonNode json() {
            return JSON.readTree(body());
        }

        String header(String name) {
            return response.headers().firstValue(name).orElse("");
        }

        void header(String stage, String name, String expected) {
            check(stage, expected.equals(header(name)), "expected " + name + ": " + expected);
        }

        void status(String stage, int expected) {
            check(stage, response.statusCode() == expected,
                    "expected HTTP " + expected + ", got " + response.statusCode());
        }
    }

    static final class DemoFailure extends RuntimeException {
        DemoFailure(String stage, String assertion) {
            super("[" + stage + "] " + assertion);
        }
    }

}
