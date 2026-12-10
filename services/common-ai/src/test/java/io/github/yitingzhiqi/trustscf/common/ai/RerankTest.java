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

/** Rerank (ADR-0007) against a local stand-in for DashScope's {@code /compatible-api/v1/reranks}. */
class RerankTest {

    private FakeProvider qwen;
    private ModelClientProperties props;

    @BeforeEach
    void setUp() {
        qwen = new FakeProvider();
        props = new ModelClientProperties();
        props.getQwen().setBaseUrl(qwen.url("/compatible-mode/v1"));
        props.getQwen().setRerankBaseUrl(qwen.url("/compatible-api/v1/"));
        props.getQwen().setRerankTimeout(Duration.ofSeconds(5));
    }

    @AfterEach
    void tearDown() {
        qwen.close();
    }

    private ModelClient client() {
        return ModelClients.create(props, "qwen-test-key", null);
    }

    private static String answer(String results, int tokens) {
        return "{\"object\":\"list\",\"model\":\"qwen3-rerank\",\"results\":[" + results
                + "],\"usage\":{\"total_tokens\":" + tokens + "}}";
    }

    @Test
    void sendsOpenAiStyleRequestAndReturnsBestFirst() {
        // Deliberately out of order: the client sorts by score itself rather than trusting the vendor.
        qwen.then(Reply.ok(answer("{\"index\":2,\"relevance_score\":0.31},{\"index\":0,\"relevance_score\":0.92},"
                + "{\"index\":1,\"relevance_score\":0.05}", 86)));

        RerankResult r = client().rerank(new RerankRequest("付款期限是多少天",
                List.of("验收合格后 30 日内付款", "今天天气晴朗", "运输温度 2 至 8 摄氏度"), null));

        assertThat(r.results()).extracting(RerankResult.Ranked::index).containsExactly(0, 2, 1);
        assertThat(r.results().getFirst().score()).isEqualTo(0.92);
        assertThat(r.provider()).isEqualTo(ModelProvider.QWEN);
        assertThat(r.model()).isEqualTo("qwen3-rerank");
        assertThat(r.usage().inputTokens()).isEqualTo(86);
        assertThat(r.latency()).isPositive();

        FakeProvider.Recorded req = qwen.requests().getFirst();
        assertThat(req.method()).isEqualTo("POST");
        assertThat(req.path()).isEqualTo("/compatible-api/v1/reranks");
        assertThat(req.header("Authorization")).isEqualTo("Bearer qwen-test-key");
        assertThat(req.body().path("model").asString()).isEqualTo("qwen3-rerank");
        assertThat(req.body().path("query").asString()).isEqualTo("付款期限是多少天");
        assertThat(req.body().path("documents")).hasSize(3);
        assertThat(req.body().path("documents").get(0).asString()).isEqualTo("验收合格后 30 日内付款");
        assertThat(req.body().path("top_n").asInt()).isEqualTo(3);
    }

    @Test
    void topNIsPassedAndCappedAtDocumentCount() {
        qwen.always(Reply.ok(answer("{\"index\":0,\"relevance_score\":0.5}", 5)));

        client().rerank(new RerankRequest("q", List.of("a", "b"), 1));
        client().rerank(new RerankRequest("q", List.of("a", "b"), 10));

        assertThat(qwen.requests()).extracting(rq -> rq.body().path("top_n").asInt()).containsExactly(1, 2);
    }

    @Test
    void unauthorizedLeaksNothing() {
        qwen.always(Reply.status(401, "{\"message\":\"bad key for query SECRET-QUERY\"}"));

        assertThatThrownBy(() -> client().rerank(RerankRequest.of("SECRET-QUERY", List.of("a"))))
                .isInstanceOfSatisfying(ModelClientException.class, e -> {
                    assertThat(e.kind()).isEqualTo(Kind.AUTH);
                    assertThat(e.statusCode()).isEqualTo(401);
                    assertThat(e.getMessage()).doesNotContain("SECRET-QUERY").doesNotContain("qwen-test-key");
                });
        assertThat(qwen.requests()).hasSize(1); // no retries on the search path
    }

    @Test
    void statusesMapToKinds() {
        qwen.then(Reply.status(429, "{}")).then(Reply.status(503, "{}")).then(Reply.status(400, "{}"));
        RerankRequest request = RerankRequest.of("q", List.of("a"));

        assertThatThrownBy(() -> client().rerank(request)).isInstanceOfSatisfying(ModelClientException.class,
                e -> assertThat(e.kind()).isEqualTo(Kind.RATE_LIMITED));
        assertThatThrownBy(() -> client().rerank(request)).isInstanceOfSatisfying(ModelClientException.class,
                e -> assertThat(e.kind()).isEqualTo(Kind.UNAVAILABLE));
        assertThatThrownBy(() -> client().rerank(request)).isInstanceOfSatisfying(ModelClientException.class,
                e -> assertThat(e.kind()).isEqualTo(Kind.BAD_REQUEST));
    }

    @Test
    void timeoutMapsToUnavailable() {
        props.getQwen().setRerankTimeout(Duration.ofMillis(300));
        qwen.always(new Reply(200, answer("{\"index\":0,\"relevance_score\":0.5}", 1), 2000));

        assertThatThrownBy(() -> client().rerank(RerankRequest.of("q", List.of("a"))))
                .isInstanceOfSatisfying(ModelClientException.class, e -> {
                    assertThat(e.kind()).isEqualTo(Kind.UNAVAILABLE);
                    assertThat(e.statusCode()).isZero();
                });
    }

    @Test
    void malformedAnswersAreInvalidResponse() {
        qwen.then(Reply.ok("not json"))
                .then(Reply.ok(answer("", 0)))
                .then(Reply.ok(answer("{\"index\":5,\"relevance_score\":0.5}", 1)))
                .then(Reply.ok(answer("{\"index\":0,\"relevance_score\":0.5},{\"index\":0,\"relevance_score\":0.4}",
                        1)))
                .then(Reply.ok(answer("{\"index\":0}", 1)));
        RerankRequest request = RerankRequest.of("q", List.of("a", "b"));

        for (int i = 0; i < 5; i++) {
            assertThatThrownBy(() -> client().rerank(request)).isInstanceOfSatisfying(ModelClientException.class,
                    e -> assertThat(e.kind()).isEqualTo(Kind.INVALID_RESPONSE));
        }
    }

    @Test
    void withoutKeyIsNotConfigured() {
        ModelClient none = ModelClients.create(props, null, null);

        assertThatThrownBy(() -> none.rerank(RerankRequest.of("q", List.of("a"))))
                .isInstanceOfSatisfying(ModelClientException.class,
                        e -> assertThat(e.kind()).isEqualTo(Kind.NOT_CONFIGURED));
        assertThat(qwen.requests()).isEmpty();
    }

    @Test
    void requestIsValidated() {
        assertThatThrownBy(() -> RerankRequest.of(" ", List.of("a"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> RerankRequest.of("q", List.of())).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> RerankRequest.of("q", List.of("a", " "))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RerankRequest("q", List.of("a"), 0)).isInstanceOf(IllegalArgumentException.class);
        List<String> tooMany = IntStream.rangeClosed(0, RerankRequest.MAX_DOCUMENTS).mapToObj(i -> "d" + i).toList();
        assertThatThrownBy(() -> RerankRequest.of("q", tooMany)).isInstanceOf(IllegalArgumentException.class);
    }
}
