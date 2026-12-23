package io.github.yitingzhiqi.trustscf.llmgateway;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import jakarta.annotation.PreDestroy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.ObjIntConsumer;
import java.util.function.UnaryOperator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.util.UriComponentsBuilder;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

@Service
final class ProxyService {

    private static final Logger log = LoggerFactory.getLogger(ProxyService.class);
    private static final Logger upstreamLog = LoggerFactory.getLogger(UpstreamMetrics.class);

    private final GatewayProperties properties;
    private final ProviderKeys keys;
    private final HttpClient transport;
    private final RestClient client;
    private final RestClient rerankClient;
    private final int responseLimit;
    private final ChatRoutes routes;
    private final CircuitBreakerRegistry breakers;
    private final UpstreamMetrics metrics;
    private final Tracer tracer;
    private final String retryAfter;
    private final String breakerPrefix;

    @Autowired(required = false)
    ProxyService(GatewayProperties properties) {
        this(properties, new SimpleMeterRegistry());
    }

    @Autowired(required = false)
    ProxyService(GatewayProperties properties, MeterRegistry meters) {
        this(properties, meters, Tracer.NOOP);
    }

    @Autowired(required = false)
    ProxyService(GatewayProperties properties, MeterRegistry meters, Tracer tracer) {
        this(properties, meters, tracer, "");
    }

    /**
     * For the model calls of the {@link SemanticCache}: one attempt each, a short timeout, and circuit breakers of its
     * own, so that giving up early here never cuts callers off from the vendor.
     */
    static ProxyService forSemanticCache(GatewayProperties p, Duration timeout, MeterRegistry meters, Tracer tracer) {
        var limited = new GatewayProperties(min(p.connectTimeout(), timeout), timeout, p.maxRequestBody(),
                p.maxResponseBody(), p.qwen(), p.deepseek(), p.openai(), false, List.of(), p.circuitBreaker(),
                p.keyDirectory(), p.rerank());
        return new ProxyService(limited, meters == null ? new SimpleMeterRegistry() : meters, tracer, "semantic-cache:");
    }

    private ProxyService(GatewayProperties properties, MeterRegistry meters, Tracer tracer, String breakerPrefix) {
        this.breakerPrefix = breakerPrefix;
        this.properties = properties;
        this.keys = new ProviderKeys(properties);
        this.tracer = tracer;
        this.routes = new ChatRoutes(properties);
        this.metrics = new UpstreamMetrics(meters, routes);
        var settings = properties.circuitBreaker();
        var config = CircuitBreakerConfig.custom()
                .slidingWindowType(CircuitBreakerConfig.SlidingWindowType.COUNT_BASED)
                .slidingWindowSize(settings.slidingWindowSize())
                .minimumNumberOfCalls(settings.minimumNumberOfCalls())
                .failureRateThreshold(settings.failureRateThreshold())
                .waitDurationInOpenState(settings.waitDurationInOpenState())
                .permittedNumberOfCallsInHalfOpenState(settings.permittedNumberOfCallsInHalfOpenState())
                // Disable the slow-call criterion while retaining failure-rate accounting.
                .slowCallDurationThreshold(Duration.ofNanos(Long.MAX_VALUE))
                .recordResult(result -> result instanceof Attempt attempt && attempt.fallbackReason() != null)
                .build();
        this.breakers = CircuitBreakerRegistry.of(config);
        this.breakers.getEventPublisher().onEntryAdded(event -> {
            CircuitBreaker breaker = event.getAddedEntry();
            metrics.registerBreaker(breaker);
            breaker.getEventPublisher().onStateTransition(change ->
                    log.atWarn().addKeyValue("breaker", change.getCircuitBreakerName())
                            .addKeyValue("from", change.getStateTransition().getFromState())
                            .addKeyValue("to", change.getStateTransition().getToState())
                            .log("LLM gateway circuit breaker transitioned"));
        });
        Duration wait = settings.waitDurationInOpenState();
        this.retryAfter = Long.toString(wait.toSeconds() + (wait.getNano() == 0 ? 0 : 1));
        long maxResponseBytes = properties.maxResponseBody().toBytes();
        if (maxResponseBytes < 1 || maxResponseBytes >= Integer.MAX_VALUE) {
            throw new IllegalArgumentException(
                    "trustscf.llm-gateway.max-response-body must be between 1 and 2147483646 bytes");
        }
        this.responseLimit = (int) maxResponseBytes;
        // HttpURLConnection's streaming mode loses the response body on HTTP 401.
        this.transport = HttpClient.newBuilder().connectTimeout(properties.connectTimeout()).build();
        this.client = client(properties.readTimeout());
        // Cutting the first attempt short only makes sense when ChatRoutes has a second one to offer.
        this.rerankClient = !properties.routesEnabled() || properties.rerank().fallback() == null ? client
                : client(min(properties.rerank().primaryTimeout(), properties.readTimeout()));
    }

    private RestClient client(Duration readTimeout) {
        var factory = new JdkClientHttpRequestFactory(transport);
        factory.setReadTimeout(readTimeout);
        return RestClient.builder().requestFactory(factory).build();
    }

    private static Duration min(Duration a, Duration b) {
        return a.compareTo(b) < 0 ? a : b;
    }

    @PreDestroy
    void closeTransport() {
        transport.shutdownNow();
    }

    Result route(String endpoint, String caller, ModelTarget requested, ObjectNode body, JsonMapper json) {
        return route(endpoint, caller, requested, body, json, null, (target, attempts) -> { }, UnaryOperator.identity());
    }

    /**
     * With a {@code stream}, the vendor's chunks go to the caller while the attempt is still running, and the reply
     * holds the completion they add up to. Once the first chunk is out there is no falling back.
     *
     * @param answering called with the target and the attempts so far, right before the first chunk goes out
     * @param redaction applied to the chat request a rerank fallback sends, like to any other chat request
     */
    Result route(String endpoint, String caller, ModelTarget requested, ObjectNode body, JsonMapper json,
            ChatStream stream, ObjIntConsumer<ModelTarget> answering, UnaryOperator<ObjectNode> redaction) {
        var targets = routes.targets(endpoint, caller, requested).iterator();
        var reasons = new ArrayList<String>();
        Attempt lastSent = null;
        Attempt lastMissingKey = null;
        int attempts = 0;
        int routeAttempt = 0;
        ModelTarget target = targets.next();
        while (true) {
            long started = System.nanoTime();
            if (stream != null) {
                ModelTarget candidate = target;
                int attempt = attempts + 1;
                stream.beforeStart(() -> answering.accept(candidate, attempt));
            }
            Attempt current = traced(endpoint, target, requested, body, json, stream, redaction);
            long elapsed = System.nanoTime() - started;
            boolean mayFallBack = current.fallbackReason() != null && (stream == null || !stream.started());
            ModelTarget fallback = mayFallBack && targets.hasNext() ? targets.next() : null;
            if (current.sent() || isCircuitOpen(current)) {
                recordAttempt(caller, endpoint, current, fallback, ++routeAttempt, elapsed);
            }
            if (current.sent()) {
                attempts++;
                lastSent = current;
            } else if (current.error().code().equals("provider_unavailable")) {
                lastMissingKey = current;
            }
            if (current.fallbackReason() == null) {
                return new Result(current, attempts, List.copyOf(reasons));
            }
            if (fallback == null) {
                Attempt selected = lastSent != null ? lastSent : lastMissingKey;
                return new Result(selected != null ? selected : current, attempts, List.copyOf(reasons));
            }
            reasons.add(current.fallbackReason());
            metrics.fallback(target.provider(), fallback.provider(), current.fallbackReason()).increment();
            target = fallback;
        }
    }

    private static boolean isCircuitOpen(Attempt attempt) {
        return attempt.error() != null && "circuit_open".equals(attempt.error().code());
    }

    /** The bounded name metrics, logs and spans use for the vendor API of this attempt. */
    private String endpointName(String endpoint, ModelTarget target) {
        return switch (upstreamEndpoint(endpoint, target)) {
            case ChatRoutes.CHAT -> target.provider().equals("openai")
                    && GatewayProperties.RESPONSES.equals(properties.openai().chatApi()) ? "responses" : "chat";
            case ChatRoutes.EMBEDDINGS -> "embeddings";
            case ChatRoutes.RERANK -> "rerank";
            default -> "other";
        };
    }

    /** Only Qwen has a rerank API; any other target of a rerank request is a chat model that scores instead. */
    private static String upstreamEndpoint(String endpoint, ModelTarget target) {
        return ChatRoutes.RERANK.equals(endpoint) && !target.provider().equals(ModelTarget.QWEN)
                ? ChatRoutes.CHAT : endpoint;
    }

    private void recordAttempt(String caller, String endpoint, Attempt attempt, ModelTarget fallback,
            int attemptNumber, long elapsed) {
        ModelTarget target = attempt.target();
        String endpointName = endpointName(endpoint, target);
        var outcome = UpstreamMetrics.Outcome.of(attempt);
        metrics.record(target.provider(), endpointName, outcome, elapsed);
        if (outcome != UpstreamMetrics.Outcome.SUCCESS) {
            // The structured console formatter already writes the request ID from MDC.
            var failure = upstreamLog.atWarn().addKeyValue("event", "upstream_failure")
                    .addKeyValue("callerId", caller)
                    .addKeyValue("provider", target.provider()).addKeyValue("model", target.model())
                    .addKeyValue("endpoint", endpointName).addKeyValue("outcome", outcome.tag())
                    .addKeyValue("status", attempt.reply() == null ? attempt.error().status() : attempt.reply().status())
                    .addKeyValue("attempt", attemptNumber)
                    .addKeyValue("latencyMs", TimeUnit.NANOSECONDS.toMillis(elapsed));
            if (fallback != null) {
                failure.addKeyValue("fallbackTo", fallback.provider());
            }
            failure.log("LLM gateway upstream attempt failed");
        }
    }

    /**
     * One span per attempt, so a trace shows which vendor failed and which one answered. Spans rather than an
     * observation: {@link UpstreamMetrics} already counts and times attempts. The vendor does not get a
     * {@code traceparent}; prompts and answers never go into a span (ADR-0038).
     */
    private Attempt traced(String endpoint, ModelTarget target, ModelTarget requested, ObjectNode body,
            JsonMapper json, ChatStream stream, UnaryOperator<ObjectNode> redaction) {
        Span span = tracer.spanBuilder().name("upstream " + target.provider()).kind(Span.Kind.CLIENT)
                .tag("gen_ai.provider.name", target.provider())
                .tag("gen_ai.request.model", target.model())
                .tag("llm.gateway.endpoint", endpointName(endpoint, target))
                .start();
        try {
            Attempt attempt = attempt(endpoint, target, requested, body, json, stream, redaction);
            span.tag("llm.gateway.outcome", attempt.sent() || isCircuitOpen(attempt)
                    ? UpstreamMetrics.Outcome.of(attempt).tag() : attempt.error().code());
            if (attempt.reply() != null) {
                span.tag("http.response.status_code", attempt.reply().status());
            }
            if (attempt.error() != null || attempt.reply().status() >= 400) {
                span.error(new UpstreamAttemptFailed());
            }
            return attempt;
        } finally {
            span.end();
        }
    }

    /** Marks a span as failed; the tags say why. */
    private static final class UpstreamAttemptFailed extends RuntimeException {
        UpstreamAttemptFailed() {
            super(null, null, false, false);
        }
    }

    private Attempt attempt(String endpoint, ModelTarget target, ModelTarget requested, ObjectNode body,
            JsonMapper json, ChatStream stream, UnaryOperator<ObjectNode> redaction) {
        GatewayProperties.Provider upstream = switch (target.provider()) {
            case ModelTarget.QWEN -> properties.qwen();
            case ModelTarget.DEEPSEEK -> properties.deepseek();
            case ModelTarget.OPENAI -> properties.openai();
            default -> throw new IllegalArgumentException("Unsupported provider");
        };
        // Read once, so one attempt never mixes two keys.
        String key = keys.current(target.provider());
        if (!StringUtils.hasText(key)) {
            var error = new GatewayError(503, "server_error", "provider_unavailable", "Provider key is not configured");
            return new Attempt(target, null, error, error.code(), false);
        }
        String called = upstreamEndpoint(endpoint, target);
        boolean scoreByChat = !called.equals(endpoint);
        String endpointName = ChatRoutes.CHAT.equals(called) ? "chat" : called.substring(1);
        CircuitBreaker breaker = breakers.circuitBreaker(breakerPrefix + target.provider() + ":" + endpointName);
        if (!breaker.tryAcquirePermission()) {
            var error = new GatewayError(503, "server_error", "circuit_open", "Upstream circuit is open", retryAfter);
            return new Attempt(target, null, error, error.code(), false);
        }

        long start = System.nanoTime();
        boolean adapt = ChatRoutes.CHAT.equals(called) && target.provider().equals("openai")
                && GatewayProperties.RESPONSES.equals(upstream.chatApi());
        boolean sent = false;
        Attempt result;
        try {
            ObjectNode rewritten = scoreByChat ? redaction.apply(ChatReranker.toChatRequest(body, target))
                    : ChatRoutes.rewrite(body, requested, target);
            if (stream != null) {
                if (adapt) {
                    // The Responses API has a stream format of its own; its answer is fetched whole (ADR-0046).
                    ChatStream.askForWholeAnswer(rewritten);
                } else {
                    ChatStream.askForUsage(rewritten);
                }
            }
            byte[] request = json.writeValueAsBytes(adapt ? OpenAiResponsesAdapter.toResponsesRequest(rewritten) : rewritten);
            sent = true;
            Reply reply = forward(upstream, key, adapt ? "/responses" : called, request, stream);
            String reason = null;
            if (reply.status() == 429) {
                reason = "upstream_429";
            } else if (reply.status() >= 500 && reply.status() < 600) {
                reason = "upstream_5xx";
            } else if (inArrears(reply, json)) {
                reason = "upstream_arrears";
            }
            result = new Attempt(target, reply, null, reason, true);
        } catch (GatewayError error) {
            String reason = switch (error.code()) {
                case "upstream_timeout", "upstream_io" -> error.code();
                default -> null;
            };
            result = new Attempt(target, null, error, reason, sent);
        } catch (RuntimeException error) {
            breaker.releasePermission();
            throw error;
        }

        if (result.fallbackReason() != null || (result.reply() != null && result.reply().status() / 100 == 2)) {
            breaker.onResult(System.nanoTime() - start, TimeUnit.NANOSECONDS, result);
        } else {
            // Ignored results do not fill the window or consume a half-open probe.
            breaker.releasePermission();
        }
        if ((adapt || scoreByChat) && result.reply() != null && result.reply().status() / 100 == 2) {
            // Circuit breaker accounting uses the upstream HTTP result.
            Reply reply = result.reply();
            try {
                byte[] answer = adapt ? OpenAiResponsesAdapter.toChatCompletion(reply.body()) : reply.body();
                Reply converted = new Reply(reply.status(), MediaType.APPLICATION_JSON_VALUE, reply.retryAfter(),
                        scoreByChat ? ChatReranker.toRerankReply(answer, body, target) : answer);
                return new Attempt(target, converted, null, null, true);
            } catch (GatewayError error) {
                return new Attempt(target, null, error, null, true);
            }
        }
        return result;
    }

    /**
     * An unpaid Alibaba Cloud account is refused as a client error with code {@code Arrearage}. It is an outage of the
     * vendor for us all the same, and the request itself is fine (ADR-0047).
     */
    private static boolean inArrears(Reply reply, JsonMapper json) {
        if (reply.status() / 100 != 4) {
            return false;
        }
        try {
            JsonNode body = json.readTree(reply.body());
            return "Arrearage".equals(body.path("error").path("code").asString(""))
                    || "Arrearage".equals(body.path("code").asString(""));
        } catch (JacksonException error) {
            return false;
        }
    }

    private Reply forward(GatewayProperties.Provider upstream, String key, String endpoint, byte[] body,
            ChatStream stream) {
        boolean rerank = endpoint.equals(ChatRoutes.RERANK);
        String baseUrl = rerank ? upstream.rerankBaseUrl() : upstream.baseUrl();
        URI uri = UriComponentsBuilder.fromUriString(baseUrl).pathSegment(endpoint.substring(1).split("/"))
                .build(true).toUri();
        try {
            return (rerank ? rerankClient : client).post().uri(uri)
                    .contentType(MediaType.APPLICATION_JSON)
                    .headers(headers -> headers.setBearerAuth(key))
                    .body(body)
                    .exchange((request, response) -> {
                        int status = response.getStatusCode().value();
                        // Close the stream here so the request factory does not drain an oversized body.
                        try (var upstreamBody = response.getBody()) {
                            if (stream != null && status == 200 && MediaType.TEXT_EVENT_STREAM
                                    .isCompatibleWith(response.getHeaders().getContentType())) {
                                return new Reply(status, MediaType.APPLICATION_JSON_VALUE, null,
                                        stream.relay(upstreamBody, responseLimit));
                            }
                            byte[] responseBody = upstreamBody.readNBytes(responseLimit + 1);
                            if (responseBody.length > responseLimit) {
                                throw new GatewayError(502, "server_error", "upstream_body_too_large",
                                        "Upstream response body exceeds the limit");
                            }
                            return new Reply(status, response.getHeaders().getFirst(HttpHeaders.CONTENT_TYPE),
                                    status == 429 ? response.getHeaders().getFirst(HttpHeaders.RETRY_AFTER) : null,
                                    responseBody);
                        }
                    });
        } catch (ResourceAccessException error) {
            if (error.getCause() instanceof HttpTimeoutException) {
                throw new GatewayError(504, "server_error", "upstream_timeout", "Upstream timed out");
            }
            throw new GatewayError(502, "server_error", "upstream_io", "Upstream connection or read failed");
        }
    }

    record Reply(int status, String contentType, String retryAfter, byte[] body) {
    }

    record Attempt(ModelTarget target, Reply reply, GatewayError error, String fallbackReason, boolean sent) {
    }

    record Result(Attempt outcome, int attempts, List<String> fallbackReasons) {
    }
}
