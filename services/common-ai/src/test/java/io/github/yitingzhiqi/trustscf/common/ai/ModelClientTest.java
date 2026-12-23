package io.github.yitingzhiqi.trustscf.common.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.yitingzhiqi.trustscf.common.ai.FakeProvider.Reply;
import io.github.yitingzhiqi.trustscf.common.ai.ModelClientException.Kind;
import java.time.Duration;
import java.util.List;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Drives the real Spring AI models and vendor SDKs against local fake servers, so the wire format
 * each protocol puts on the network is checked, not mocked.
 */
class ModelClientTest {

    private FakeProvider qwen;
    private FakeProvider claude;
    private FakeProvider openai;
    private ModelClientProperties props;

    @BeforeEach
    void setUp() {
        qwen = new FakeProvider();
        claude = new FakeProvider();
        openai = new FakeProvider();
        props = new ModelClientProperties();
        props.getQwen().setBaseUrl(qwen.url("/compatible-mode/v1"));
        props.getClaude().setBaseUrl(claude.url(""));
        props.getOpenai().setBaseUrl(openai.url("/v1"));
        props.setMaxRetries(0);
        props.setTimeout(Duration.ofSeconds(5));
    }

    @AfterEach
    void tearDown() {
        qwen.close();
        claude.close();
        openai.close();
    }

    private ModelClient client() {
        return ModelClients.create(props, "qwen-test-key", "claude-test-key");
    }

    @Test
    void qwenChatSpeaksOpenAiProtocol() {
        qwen.then(Reply.ok(FakeProvider.openAiChat("应收账款是什么", "stop", 12, 7)));

        ChatResult r = client().chat(ChatRequest.of("You answer briefly.", "什么是应收账款？")
                .withMaxTokens(50).withTemperature(0.2).withSeed(7));

        assertThat(r.text()).isEqualTo("应收账款是什么");
        assertThat(r.provider()).isEqualTo(ModelProvider.QWEN);
        assertThat(r.model()).isEqualTo("qwen-plus");
        assertThat(r.finishReason()).isEqualTo("stop");
        assertThat(r.truncated()).isFalse();
        assertThat(r.usage()).isEqualTo(new TokenUsage(12, 7));
        assertThat(r.latency()).isPositive();

        FakeProvider.Recorded req = qwen.requests().getFirst();
        assertThat(req.method()).isEqualTo("POST");
        assertThat(req.path()).isEqualTo("/compatible-mode/v1/chat/completions");
        assertThat(req.header("Authorization")).isEqualTo("Bearer qwen-test-key");
        assertThat(req.body().get("model").asString()).isEqualTo("qwen-plus");
        assertThat(req.body().get("max_tokens").asInt()).isEqualTo(50);
        assertThat(req.body().get("temperature").asDouble()).isEqualTo(0.2);
        assertThat(req.body().get("seed").asInt()).isEqualTo(7);
        assertThat(req.body().get("enable_thinking").asBoolean()).isFalse();
        var messages = req.body().get("messages");
        assertThat(messages.size()).isEqualTo(2);
        assertThat(messages.get(0).get("role").asString()).isEqualTo("system");
        assertThat(messages.get(1).get("role").asString()).isEqualTo("user");
        assertThat(claude.requests()).isEmpty();
    }

    @Test
    void claudeChatSpeaksAnthropicProtocol() {
        claude.then(Reply.ok(FakeProvider.anthropicMessage("Receivable confirmed.", "max_tokens", 20, 64)));

        ChatResult r = client().chat(ChatRequest.of("You answer briefly.", "Explain a receivable.")
                .withProvider(ModelProvider.CLAUDE).withMaxTokens(64).withTemperature(0.0).withSeed(7));

        assertThat(r.text()).isEqualTo("Receivable confirmed.");
        assertThat(r.provider()).isEqualTo(ModelProvider.CLAUDE);
        assertThat(r.model()).isEqualTo("claude-haiku-5-5");
        assertThat(r.finishReason()).isEqualTo("length");
        assertThat(r.truncated()).isTrue();
        assertThat(r.usage()).isEqualTo(new TokenUsage(20, 64));

        FakeProvider.Recorded req = claude.requests().getFirst();
        assertThat(req.path()).isEqualTo("/v1/messages");
        assertThat(req.header("x-api-key")).isEqualTo("claude-test-key");
        assertThat(req.header("anthropic-version")).isNotBlank();
        assertThat(req.header("Authorization")).isNull();
        assertThat(req.body().get("model").asString()).isEqualTo("claude-haiku-5-5");
        assertThat(req.body().get("max_tokens").asInt()).isEqualTo(64);
        assertThat(req.body().has("temperature")).isFalse();
        assertThat(req.body().has("seed")).isFalse();
        // The system prompt is a top-level field, not a message.
        assertThat(req.body().get("system").toString()).contains("You answer briefly.");
        var messages = req.body().get("messages");
        assertThat(messages.size()).isEqualTo(1);
        assertThat(messages.get(0).get("role").asString()).isEqualTo("user");
        assertThat(qwen.requests()).isEmpty();
    }

    @Test
    void openAiChatSendsReasoningModelParameters() {
        openai.then(Reply.ok(FakeProvider.openAiChat("{\"correct\":true}", "stop", 30, 90)));
        ModelClient client = ModelClients.create(props, "qwen-test-key", null, "openai-test-key");

        ChatResult r = client.chat(ChatRequest.of("You are a strict grader.", "评分")
                .withProvider(ModelProvider.OPENAI).withMaxTokens(4000).withTemperature(0.0).withSeed(7));

        assertThat(r.text()).isEqualTo("{\"correct\":true}");
        assertThat(r.provider()).isEqualTo(ModelProvider.OPENAI);
        FakeProvider.Recorded req = openai.requests().getFirst();
        assertThat(req.path()).isEqualTo("/v1/chat/completions");
        assertThat(req.header("Authorization")).isEqualTo("Bearer openai-test-key");
        assertThat(req.body().get("model").asString()).isEqualTo("gpt-5.5");
        assertThat(req.body().get("max_completion_tokens").asInt()).isEqualTo(4000);
        assertThat(req.body().has("max_tokens")).isFalse();
        assertThat(req.body().has("temperature")).isFalse();
        assertThat(req.body().has("seed")).isFalse();
        assertThat(req.body().has("enable_thinking")).isFalse();
        assertThat(req.body().get("reasoning_effort").asString()).isEqualTo("medium");
        assertThat(qwen.requests()).isEmpty();
    }

    @Test
    void openAiGetsTheTemperatureOnlyWithReasoningOff() {
        openai.then(Reply.ok(FakeProvider.openAiChat("ok", "stop", 1, 1)));
        props.getOpenai().setReasoningEffort("none");

        ModelClients.create(props, null, null, "openai-test-key")
                .chat(ChatRequest.of("q").withProvider(ModelProvider.OPENAI).withTemperature(0.0));

        assertThat(openai.requests().getFirst().body().get("temperature").asDouble()).isZero();
    }

    @Test
    void openAiIsNotWiredWithoutItsKey() {
        assertThatThrownBy(() -> client().chat(ChatRequest.of("hi").withProvider(ModelProvider.OPENAI)))
                .isInstanceOfSatisfying(ModelClientException.class,
                        e -> assertThat(e.kind()).isEqualTo(Kind.NOT_CONFIGURED));
        assertThat(openai.requests()).isEmpty();
    }

    @Test
    void openAiUnauthorizedLeaksNoKey() {
        openai.then(Reply.status(401, "{\"error\":{\"message\":\"Incorrect API key provided: openai-test-key\"}}"));
        ModelClient client = ModelClients.create(props, null, null, "openai-test-key");

        assertThatThrownBy(() -> client.chat(ChatRequest.of("hi").withProvider(ModelProvider.OPENAI)))
                .isInstanceOfSatisfying(ModelClientException.class, e -> {
                    assertThat(e.kind()).isEqualTo(Kind.AUTH);
                    assertNothingLeaksInChain(e, "openai-test-key");
                });
    }

    @Test
    void multiTurnConversationKeepsOrder() {
        claude.then(Reply.ok(FakeProvider.anthropicMessage("third", "end_turn", 1, 1)));

        client().chat(new ChatRequest(ModelProvider.CLAUDE, null,
                List.of(ChatMessage.user("first"), ChatMessage.assistant("second"), ChatMessage.user("third?")),
                null, null));

        var req = claude.requests().getFirst();
        var messages = req.body().get("messages");
        assertThat(messages.size()).isEqualTo(3);
        assertThat(messages.get(1).get("role").asString()).isEqualTo("assistant");
        assertThat(req.body().get("max_tokens").asInt()).isEqualTo(props.getMaxTokens());
        assertThat(req.body().has("system")).isFalse();
    }

    @Test
    void defaultProviderComesFromProperties() {
        props.setDefaultChatProvider(ModelProvider.CLAUDE);
        claude.then(Reply.ok(FakeProvider.anthropicMessage("ok", "end_turn", 1, 1)));

        assertThat(client().chat(ChatRequest.of("hi")).provider()).isEqualTo(ModelProvider.CLAUDE);
        assertThat(qwen.requests()).isEmpty();
    }

    @Test
    void embeddingsAreBatchedAndReturnedInInputOrder() {
        qwen.then(FakeProvider.openAiEmbeddings(0, 0))
                .then(FakeProvider.openAiEmbeddings(10, 0))
                .then(FakeProvider.openAiEmbeddings(20, 0));
        List<String> texts = IntStream.range(0, 23).mapToObj(i -> "chunk " + i).toList();

        EmbeddingResult r = client().embed(new EmbeddingRequest(texts, 64));

        assertThat(r.vectors()).hasSize(23);
        for (int i = 0; i < 23; i++) {
            assertThat(r.vectors().get(i)).hasSize(64);
            assertThat(r.vectors().get(i)[0]).isEqualTo((float) i);
        }
        assertThat(r.dimensions()).isEqualTo(64);
        assertThat(r.model()).isEqualTo("text-embedding-v4");
        assertThat(r.usage().inputTokens()).isEqualTo(23 * 3);

        var requests = qwen.requests();
        assertThat(requests).extracting(q -> q.body().get("input").size()).containsExactly(10, 10, 3);
        for (var req : requests) {
            assertThat(req.path()).isEqualTo("/compatible-mode/v1/embeddings");
            assertThat(req.body().get("model").asString()).isEqualTo("text-embedding-v4");
            assertThat(req.body().get("dimensions").asInt()).isEqualTo(64);
            assertThat(req.body().get("encoding_format").asString()).isEqualTo("float");
        }
        assertThat(requests.getFirst().body().get("input").get(0).asString()).isEqualTo("chunk 0");
    }

    @Test
    void embeddingDefaultDimensionsComeFromProperties() {
        props.getQwen().setEmbeddingDimensions(128);
        qwen.then(FakeProvider.openAiEmbeddings(0, 0));

        EmbeddingResult r = client().embed(EmbeddingRequest.of(List.of("a")));

        assertThat(r.dimensions()).isEqualTo(128);
        assertThat(qwen.requests().getFirst().body().get("dimensions").asInt()).isEqualTo(128);
    }

    /** Vectors of two models must never be mixed, so the named model is asked, and nobody else when it fails. */
    @Test
    void embeddingsComeFromTheNamedModelOnly() {
        props.setMaxRetries(0);
        try (FakeProvider openai = new FakeProvider()) {
            props.getOpenai().setBaseUrl(openai.url("/v1"));
            openai.then(FakeProvider.openAiEmbeddings(7, 0));
            ModelClient client = ModelClients.create(props, "qwen-test-key", null, "openai-test-key");
            var small = EmbeddingModelId.parse("openai/text-embedding-3-small");

            EmbeddingResult r = client.embed(new EmbeddingRequest(List.of("a"), 64, small));

            assertThat(r.provider()).isEqualTo(ModelProvider.OPENAI);
            assertThat(r.model()).isEqualTo("text-embedding-3-small");
            assertThat(r.vectors().getFirst()[0]).isEqualTo(7f);
            var sent = openai.requests().getFirst();
            assertThat(sent.path()).isEqualTo("/v1/embeddings");
            assertThat(sent.header("Authorization")).isEqualTo("Bearer openai-test-key");
            assertThat(sent.body().get("model").asString()).isEqualTo("text-embedding-3-small");
            assertThat(sent.body().get("dimensions").asInt()).isEqualTo(64);

            openai.always(Reply.status(503, "{}"));
            assertThatThrownBy(() -> client.embed(new EmbeddingRequest(List.of("a"), 64, small)))
                    .isInstanceOfSatisfying(ModelClientException.class, e -> {
                        assertThat(e.kind()).isEqualTo(Kind.UNAVAILABLE);
                        assertThat(e.provider()).isEqualTo(ModelProvider.OPENAI);
                    });
        }
        assertThat(qwen.requests()).isEmpty();
    }

    @Test
    void aNamedEmbeddingModelWithoutAKeyIsNotConfigured() {
        assertThatThrownBy(() -> client().embed(new EmbeddingRequest(List.of("a"), 64,
                EmbeddingModelId.parse("openai/text-embedding-3-large"))))
                .isInstanceOfSatisfying(ModelClientException.class, e -> {
                    assertThat(e.kind()).isEqualTo(Kind.NOT_CONFIGURED);
                    assertThat(e.provider()).isEqualTo(ModelProvider.OPENAI);
                });
    }

    @Test
    void embeddingWithWrongVectorSizeIsRejected() {
        qwen.then(FakeProvider.openAiEmbeddings(0, 8));

        assertThatThrownBy(() -> client().embed(new EmbeddingRequest(List.of("a"), 64)))
                .isInstanceOfSatisfying(ModelClientException.class,
                        e -> assertThat(e.kind()).isEqualTo(Kind.INVALID_RESPONSE));
    }

    @Test
    void unauthorizedIsNotRetriedAndLeaksNothing() {
        props.setMaxRetries(2);
        // A vendor error body may echo the request; it must not end up in the exception message.
        qwen.always(Reply.status(401, "{\"error\":{\"message\":\"bad key for prompt SECRET-PROMPT\"}}"));

        assertThatThrownBy(() -> client().chat(ChatRequest.of("SECRET-PROMPT")))
                .isInstanceOfSatisfying(ModelClientException.class, e -> {
                    assertThat(e.kind()).isEqualTo(Kind.AUTH);
                    assertThat(e.statusCode()).isEqualTo(401);
                    assertThat(e.retryable()).isFalse();
                    assertThat(e.getMessage()).doesNotContain("SECRET-PROMPT").doesNotContain("qwen-test-key");
                    assertNothingLeaksInChain(e, "SECRET-PROMPT");
                    // Class names and stack traces survive for debugging.
                    assertThat(e.getCause()).isInstanceOf(ErrorTranslator.ScrubbedCause.class);
                    assertThat(e.getCause().getStackTrace()).isNotEmpty();
                });
        assertThat(qwen.requests()).hasSize(1);
    }

    @Test
    void anthropicErrorBodyDoesNotReachTheCauseChain() {
        claude.always(Reply.status(400,
                "{\"type\":\"error\",\"error\":{\"type\":\"invalid_request_error\",\"message\":\"bad: SECRET-PROMPT\"}}"));

        assertThatThrownBy(() -> client().chat(ChatRequest.of("SECRET-PROMPT").withProvider(ModelProvider.CLAUDE)))
                .isInstanceOfSatisfying(ModelClientException.class, e -> {
                    assertThat(e.kind()).isEqualTo(Kind.BAD_REQUEST);
                    assertNothingLeaksInChain(e, "SECRET-PROMPT");
                });
    }

    /** Walks message, causes and suppressed exceptions, as a logger printing the stack trace would. */
    private static void assertNothingLeaksInChain(Throwable top, String secret) {
        java.io.StringWriter printed = new java.io.StringWriter();
        top.printStackTrace(new java.io.PrintWriter(printed));
        assertThat(printed.toString()).doesNotContain(secret).doesNotContain("test-key");
    }

    @Test
    void rateLimitIsRetriedBySdkThenReported() {
        props.setMaxRetries(1);
        claude.always(Reply.status(429, "{\"type\":\"error\",\"error\":{\"type\":\"rate_limit_error\",\"message\":\"slow down\"}}"));

        assertThatThrownBy(() -> client().chat(ChatRequest.of("hi").withProvider(ModelProvider.CLAUDE)))
                .isInstanceOfSatisfying(ModelClientException.class, e -> {
                    assertThat(e.kind()).isEqualTo(Kind.RATE_LIMITED);
                    assertThat(e.retryable()).isTrue();
                    assertThat(e.provider()).isEqualTo(ModelProvider.CLAUDE);
                });
        assertThat(claude.requests()).hasSize(2);
    }

    @Test
    void transientServerErrorRecoversWithinRetries() {
        props.setMaxRetries(1);
        qwen.then(Reply.status(503, "{\"error\":\"busy\"}"))
                .then(Reply.ok(FakeProvider.openAiChat("ok", "stop", 1, 1)));

        assertThat(client().chat(ChatRequest.of("hi")).text()).isEqualTo("ok");
        assertThat(qwen.requests()).hasSize(2);
    }

    @Test
    void serverErrorsMapToUnavailable() {
        claude.always(Reply.status(529, "{\"type\":\"error\",\"error\":{\"type\":\"overloaded_error\",\"message\":\"x\"}}"));
        assertThatThrownBy(() -> client().chat(ChatRequest.of("hi").withProvider(ModelProvider.CLAUDE)))
                .isInstanceOfSatisfying(ModelClientException.class,
                        e -> assertThat(e.kind()).isEqualTo(Kind.UNAVAILABLE));
    }

    @Test
    void badRequestMapsToBadRequest() {
        qwen.always(Reply.status(400, "{\"error\":{\"message\":\"model not found\"}}"));
        assertThatThrownBy(() -> client().chat(ChatRequest.of("hi")))
                .isInstanceOfSatisfying(ModelClientException.class, e -> {
                    assertThat(e.kind()).isEqualTo(Kind.BAD_REQUEST);
                    assertThat(e.retryable()).isFalse();
                });
    }

    @Test
    void timeoutMapsToUnavailable() {
        props.setTimeout(Duration.ofMillis(300));
        qwen.always(new Reply(200, FakeProvider.openAiChat("late", "stop", 1, 1), 2000));

        assertThatThrownBy(() -> client().chat(ChatRequest.of("hi")))
                .isInstanceOfSatisfying(ModelClientException.class, e -> {
                    assertThat(e.kind()).isEqualTo(Kind.UNAVAILABLE);
                    assertThat(e.statusCode()).isZero();
                });
    }

    @Test
    void emptyAnswerIsInvalidResponse() {
        qwen.then(Reply.ok(FakeProvider.openAiChat("", "stop", 1, 0)));
        assertThatThrownBy(() -> client().chat(ChatRequest.of("hi")))
                .isInstanceOfSatisfying(ModelClientException.class,
                        e -> assertThat(e.kind()).isEqualTo(Kind.INVALID_RESPONSE));
    }

    @Test
    void providerWithoutKeyIsNotConfigured() {
        ModelClient onlyClaude = ModelClients.create(props, " ", "claude-test-key");

        assertThatThrownBy(() -> onlyClaude.chat(ChatRequest.of("hi").withProvider(ModelProvider.QWEN)))
                .isInstanceOfSatisfying(ModelClientException.class,
                        e -> assertThat(e.kind()).isEqualTo(Kind.NOT_CONFIGURED));
        assertThatThrownBy(() -> onlyClaude.embed(EmbeddingRequest.of(List.of("a"))))
                .isInstanceOfSatisfying(ModelClientException.class,
                        e -> assertThat(e.kind()).isEqualTo(Kind.NOT_CONFIGURED));
        assertThat(qwen.requests()).isEmpty();
    }

    @Test
    void unsupportedDefaultDimensionsFailAtStartup() {
        props.getQwen().setEmbeddingDimensions(100);
        assertThatThrownBy(this::client).isInstanceOf(IllegalArgumentException.class);
    }
}
