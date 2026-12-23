package io.github.yitingzhiqi.trustscf.llmgateway;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.headers.Header;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.parameters.RequestBody;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.spi.LoggingEventBuilder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

@Tag(name = "Models", description = "`model` is always `<provider>/<model>`, for example `qwen/qwen-plus`")
@RestController
final class ProxyController {

    private static final String CALLER_HEADER = "X-Caller-Id";
    private static final String SERVED_MODEL = "X-Gateway-Served-Model";
    private static final String CACHE = "X-Gateway-Cache";
    /** Understood by the OpenAI SDKs: "false" makes them report the error at once instead of retrying. */
    private static final String SHOULD_RETRY = "X-Should-Retry";
    private static final String ATTEMPTS = "X-Gateway-Attempts";
    private static final Logger log = LoggerFactory.getLogger(ProxyController.class);

    private final ProxyService proxy;
    private final JsonMapper json;
    private final int bodyLimit;
    private final CallerRateLimits rateLimits;
    private final ResponseCaches caches;
    private final PromptRedactor redactor;
    private final BillingUsage billing;
    private final SemanticCache semantic;

    ProxyController(ProxyService proxy, JsonMapper json, GatewayProperties properties,
            CallerRateLimits rateLimits, ResponseCaches caches, PromptRedactor redactor,
            Optional<BillingUsage> billing) {
        this(proxy, json, properties, rateLimits, caches, redactor, billing, SemanticCache.disabled());
    }

    @Autowired
    ProxyController(ProxyService proxy, JsonMapper json, GatewayProperties properties,
            CallerRateLimits rateLimits, ResponseCaches caches, PromptRedactor redactor,
            Optional<BillingUsage> billing, SemanticCache semantic) {
        this.semantic = semantic;
        this.redactor = redactor;
        this.billing = billing.orElseGet(BillingUsage::disabled);
        this.caches = caches;
        this.rateLimits = rateLimits;
        this.proxy = proxy;
        this.json = json;
        this.bodyLimit = Math.toIntExact(properties.maxRequestBody().toBytes());
        if (bodyLimit < 1 || bodyLimit == Integer.MAX_VALUE) {
            throw new IllegalArgumentException("trustscf.llm-gateway.max-request-body must be between 1 and 2147483646 bytes");
        }
    }

    @Operation(summary = "Create a chat completion",
            description = "OpenAI Chat Completions format; fields not listed are passed on. Falls back to another "
                    + "vendor on 429, 5xx, timeout or an open circuit. With `stream: true` the answer comes as "
                    + "`text/event-stream` in the OpenAI chunk format, ended by `[DONE]`; if the vendor fails after "
                    + "the first chunk, the last event is an `error` object instead.")
    @RequestBody(required = true, content = @Content(mediaType = MediaType.APPLICATION_JSON_VALUE,
            schema = @Schema(implementation = OpenAiShapes.Chat.class)))
    @ApiResponse(responseCode = "200", description = "The completion, as the vendor sent it",
            headers = {
                @Header(name = SERVED_MODEL, description = "The model that answered, `<provider>/<model>`",
                        schema = @Schema(type = "string")),
                @Header(name = ATTEMPTS, description = "Vendor calls made; 0 on a cache hit",
                        schema = @Schema(type = "integer")),
                @Header(name = CACHE, description = "hit, semantic_hit (an answer to the same question in other words), miss, "
                        + "skip, bypass, disabled or unavailable",
                        schema = @Schema(type = "string"))},
            content = {
                @Content(mediaType = MediaType.APPLICATION_JSON_VALUE,
                        schema = @Schema(implementation = OpenAiShapes.Completion.class)),
                @Content(mediaType = MediaType.TEXT_EVENT_STREAM_VALUE, schema = @Schema(type = "string"))})
    @ApiResponse(responseCode = "400",
            description = "Not a JSON object, or unknown provider or model format")
    @ApiResponse(responseCode = "401", description = "`X-Caller-Id` is missing or malformed")
    @ApiResponse(responseCode = "413", description = "The request body is too large")
    @ApiResponse(responseCode = "429",
            description = "The caller used up its requests per minute or tokens per day; see `Retry-After`")
    @ApiResponse(responseCode = "502", description = "The vendor connection failed, or its answer was unusable")
    @ApiResponse(responseCode = "503", description = "No vendor available: key missing or circuit open")
    @ApiResponse(responseCode = "504", description = "The vendor timed out")
    @PostMapping("/v1/chat/completions")
    void chat(HttpServletRequest request, HttpServletResponse response) throws IOException {
        handle(ChatRoutes.CHAT, request, response);
    }

    @Operation(summary = "Create embeddings",
            description = "Qwen or OpenAI. Never falls back to another vendor: vectors of different models cannot be "
                    + "compared, so the caller has to choose the other model itself.")
    @RequestBody(required = true, content = @Content(mediaType = MediaType.APPLICATION_JSON_VALUE,
            schema = @Schema(implementation = OpenAiShapes.Embeddings.class)))
    @ApiResponse(responseCode = "200", description = "The embeddings",
            headers = {
                @Header(name = SERVED_MODEL, description = "The model that answered, `<provider>/<model>`",
                        schema = @Schema(type = "string")),
                @Header(name = ATTEMPTS, description = "Vendor calls made; 0 on a cache hit",
                        schema = @Schema(type = "integer")),
                @Header(name = CACHE, description = "hit, miss, skip, bypass, disabled or unavailable",
                        schema = @Schema(type = "string"))},
            content = @Content(mediaType = MediaType.APPLICATION_JSON_VALUE,
                    schema = @Schema(implementation = OpenAiShapes.EmbeddingsReply.class)))
    @ApiResponse(responseCode = "400",
            description = "Not a JSON object, unknown provider or model format, or streaming requested")
    @ApiResponse(responseCode = "401", description = "`X-Caller-Id` is missing or malformed")
    @ApiResponse(responseCode = "413", description = "The request body is too large")
    @ApiResponse(responseCode = "429",
            description = "The caller used up its requests per minute or tokens per day; see `Retry-After`")
    @ApiResponse(responseCode = "502", description = "The vendor connection failed, or its answer was unusable")
    @ApiResponse(responseCode = "503", description = "No vendor available: key missing or circuit open")
    @ApiResponse(responseCode = "504", description = "The vendor timed out")
    @PostMapping("/v1/embeddings")
    void embeddings(HttpServletRequest request, HttpServletResponse response) throws IOException {
        handle(ChatRoutes.EMBEDDINGS, request, response);
    }

    @Operation(summary = "Rerank documents",
            description = "Ask for a Qwen model. When Qwen fails, a chat model of another vendor scores the documents "
                    + "instead; `X-Gateway-Served-Model` names it. Its scores order the documents but are not on the "
                    + "same scale.")
    @RequestBody(required = true, content = @Content(mediaType = MediaType.APPLICATION_JSON_VALUE,
            schema = @Schema(implementation = OpenAiShapes.Rerank.class)))
    @ApiResponse(responseCode = "200", description = "The ranking",
            headers = {
                @Header(name = SERVED_MODEL, description = "The model that answered, `<provider>/<model>`",
                        schema = @Schema(type = "string")),
                @Header(name = ATTEMPTS, description = "Vendor calls made; 0 on a cache hit",
                        schema = @Schema(type = "integer")),
                @Header(name = CACHE, description = "hit, miss, skip, bypass, disabled or unavailable",
                        schema = @Schema(type = "string"))},
            content = @Content(mediaType = MediaType.APPLICATION_JSON_VALUE,
                    schema = @Schema(implementation = OpenAiShapes.RerankReply.class)))
    @ApiResponse(responseCode = "400",
            description = "Not a JSON object, unknown provider or model format, or streaming requested")
    @ApiResponse(responseCode = "401", description = "`X-Caller-Id` is missing or malformed")
    @ApiResponse(responseCode = "413", description = "The request body is too large")
    @ApiResponse(responseCode = "429",
            description = "The caller used up its requests per minute or tokens per day; see `Retry-After`")
    @ApiResponse(responseCode = "502", description = "The vendor connection failed, or its answer was unusable")
    @ApiResponse(responseCode = "503", description = "No vendor available: key missing or circuit open")
    @ApiResponse(responseCode = "504", description = "The vendor timed out")
    @PostMapping("/v1/reranks")
    void rerank(HttpServletRequest request, HttpServletResponse response) throws IOException {
        handle(ChatRoutes.RERANK, request, response);
    }

    private void handle(String endpoint, HttpServletRequest request, HttpServletResponse response) throws IOException {
        long start = System.nanoTime();
        String caller = null;
        String provider = null;
        String model = null;
        int status = 500;
        JsonNode usage = null;
        String rateLimit = rateLimits.initialStatus();
        String cacheStatus = caches.initialStatus();
        long chargedTokens = 0;
        boolean usageMissing = false;
        ProxyService.Result result = null;
        ModelTarget served = null;
        ChatStream stream = null;
        Map<String, Integer> redactions = Map.of();
        response.setIntHeader(ATTEMPTS, 0);
        try {
            caller = callerId(request);
            ObjectNode body = readBody(request);
            ModelTarget route = modelRoute(body);
            validateRoute(endpoint, route);
            provider = route.provider();
            model = route.model();
            boolean streaming = ChatStream.requested(body);
            if (streaming && !ChatRoutes.CHAT.equals(endpoint)) {
                throw GatewayError.invalid("stream_unsupported", "Only chat completions can be streamed");
            }
            var decision = rateLimits.check(caller);
            rateLimit = decision.status();
            if (decision.rejected()) {
                response.setIntHeader("X-RateLimit-Limit-Requests", decision.requestLimit());
                response.setIntHeader("X-RateLimit-Remaining-Requests", decision.remainingRequests());
                response.setIntHeader("X-RateLimit-Remaining-Tokens", decision.remainingTokens());
                String message = rateLimit.equals("quota_exceeded")
                        ? "Daily token quota exceeded" : "Request rate limit exceeded";
                throw new GatewayError(429, "rate_limit_error", rateLimit, message,
                        Long.toString(decision.retryAfter()));
            }
            var redaction = redactor.redact(endpoint, body);
            redactions = redaction.counts();
            var exact = caches.lookup(endpoint, caller, body, redaction.cacheSegment(),
                    Collections.list(request.getHeaders(HttpHeaders.CACHE_CONTROL)));
            var probe = semantic.probe(endpoint, caller, body, redaction, exact, decision);
            var similar = probe == null ? null : semantic.find(probe);
            var cached = similar == null ? exact
                    : new ResponseCaches.Lookup(SemanticCache.HIT, exact.key(), similar);
            cacheStatus = cached.status();
            if (streaming) {
                stream = new ChatStream(json, response, body, redaction);
            }
            if (cached.entry() != null) {
                var entry = cached.entry();
                served = ModelTarget.parse(entry.servedModel());
                status = entry.status();
                usage = usage(entry.body());
                usageMissing = usageTokens(usage) == null;
                response.setHeader(SERVED_MODEL, entry.servedModel());
                response.setHeader(CACHE, cacheStatus);
                if (stream != null) {
                    stream.replay(entry.body());
                } else {
                    writeReply(response, status, entry.contentType(), null,
                            redaction.restoreReply(response, status, entry.body()));
                }
                return;
            }
            result = proxy.route(endpoint, caller, route, redaction.body(), json, stream, (target, attempts) -> {
                response.setIntHeader(ATTEMPTS, attempts);
                response.setHeader(SERVED_MODEL, target.qualifiedName());
                response.setHeader(CACHE, cached.status());
            }, chat -> redactor.redact(ChatRoutes.CHAT, chat).body());
            var outcome = result.outcome();
            if (outcome.error() != null && outcome.error().status() / 100 == 5) {
                redaction.setReplyHeader(response);
            }
            served = outcome.target();
            response.setIntHeader(ATTEMPTS, result.attempts());
            response.setHeader(SERVED_MODEL, served.qualifiedName());
            if (outcome.error() != null) {
                response.setHeader(CACHE, cacheStatus);
                throw outcome.error();
            }
            ProxyService.Reply reply = outcome.reply();
            status = reply.status();
            usage = usage(reply.body());
            if (status / 100 == 2) {
                Long tokens = usageTokens(usage);
                usageMissing = tokens == null;
                chargedTokens = rateLimits.charge(decision, usageMissing ? 0 : tokens);
            }
            if (stream != null && status / 100 == 2) {
                if (!stream.started()) {
                    // A vendor API without a stream of its own answered with a whole completion.
                    stream.replay(reply.body());
                }
                if (stream.lossless()) {
                    cacheStatus = store(endpoint, cached, result, probe);
                }
                return;
            }
            cacheStatus = store(endpoint, cached, result, probe);
            response.setHeader(CACHE, cacheStatus.equals("too_large") ? "miss" : cacheStatus);
            writeReply(response, status, reply.contentType(), reply.retryAfter(),
                    redaction.restoreReply(response, status, reply.body()));
        } catch (GatewayError error) {
            status = error.status();
            if (stream != null && stream.started()) {
                stream.fail(error);
                usageMissing = true;
                return;
            }
            response.setStatus(status);
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            if (error.retryAfter() != null) {
                response.setHeader(HttpHeaders.RETRY_AFTER, error.retryAfter());
            }
            if (endpoint.equals(ChatRoutes.EMBEDDINGS) && "circuit_open".equals(error.code())) {
                // OpenAI SDKs would sleep for Retry-After and hold the caller's search meanwhile. The caller has
                // other vectors, BM25 or its own retry instead (ADR-0047).
                response.setHeader(SHOULD_RETRY, "false");
            }
            json.writeValue(response.getOutputStream(), ChatStream.errorBody(error));
        } finally {
            long latencyMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            var row = billing.prepare(caller, endpoint, provider, model, served, status, usage, cacheStatus,
                    result, latencyMs, stream != null && stream.started() && status / 100 != 2);
            LoggingEventBuilder event = log.atInfo().addKeyValue("callerId", caller)
                    .addKeyValue("endpoint", "/v1" + endpoint).addKeyValue("provider", provider)
                    .addKeyValue("model", model).addKeyValue("status", status)
                    .addKeyValue("servedProvider", served == null ? null : served.provider())
                    .addKeyValue("servedModel", served == null ? null : served.model())
                    .addKeyValue("attempts", result == null ? 0 : result.attempts())
                    .addKeyValue("fallbackReasons", result == null ? List.of() : result.fallbackReasons())
                    .addKeyValue("rateLimit", rateLimit)
                    .addKeyValue("cache", cacheStatus)
                    .addKeyValue("redactions", redactions)
                    .addKeyValue("chargedTokens", chargedTokens);
            billing.logFields(event, row);
            if (stream != null) {
                event.addKeyValue("stream", true).addKeyValue("firstChunkMs", stream.firstChunkMs())
                        .addKeyValue("callerGone", stream.callerGone());
            }
            event.addKeyValue("usageMissing", usageMissing).addKeyValue("latencyMs", latencyMs);
            token(event, usage, "prompt_tokens", "promptTokens");
            token(event, usage, "completion_tokens", "completionTokens");
            token(event, usage, "total_tokens", "totalTokens");
            if (row != null) {
                event.addKeyValue("usageRecordId", row.requestId());
            }
            event.log("LLM gateway request");
            billing.record(row);
        }
    }

    private String store(String endpoint, ResponseCaches.Lookup lookup, ProxyService.Result result,
            SemanticCache.Probe probe) {
        String status = caches.store(endpoint, lookup, result);
        if (probe != null && status.equals("miss") && ResponseCaches.cacheable(lookup, result)) {
            semantic.remember(probe);
        }
        return status;
    }

    private static void writeReply(HttpServletResponse response, int status, String contentType, String retryAfter,
            byte[] body) throws IOException {
        response.setStatus(status);
        if (contentType != null) {
            response.setHeader(HttpHeaders.CONTENT_TYPE, contentType);
        }
        if (retryAfter != null) {
            response.setHeader(HttpHeaders.RETRY_AFTER, retryAfter);
        }
        response.getOutputStream().write(body);
    }

    private static String callerId(HttpServletRequest request) {
        var headers = request.getHeaders(CALLER_HEADER);
        if (headers.hasMoreElements()) {
            String id = headers.nextElement();
            if (!headers.hasMoreElements() && ChatRoutes.CALLER_ID.matcher(id).matches()) {
                return id;
            }
        }
        throw new GatewayError(401, "authentication_error", "invalid_caller_id", "Missing or invalid X-Caller-Id");
    }

    private ObjectNode readBody(HttpServletRequest request) {
        if (request.getContentLengthLong() > bodyLimit) {
            throw bodyTooLarge();
        }
        try {
            byte[] bytes = request.getInputStream().readNBytes(bodyLimit + 1);
            if (bytes.length > bodyLimit) {
                throw bodyTooLarge();
            }
            JsonNode body = json.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
                    DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).readTree(bytes);
            if (body instanceof ObjectNode object) {
                return object;
            }
        } catch (IOException | JacksonException ignored) {
            // Parse failures can carry fragments of the input.
        }
        throw GatewayError.invalid("invalid_json", "Request body must be a JSON object");
    }

    private static GatewayError bodyTooLarge() {
        return new GatewayError(413, "invalid_request_error", "body_too_large", "Request body exceeds the limit");
    }

    private static ModelTarget modelRoute(ObjectNode body) {
        JsonNode value = body.path("model");
        ModelTarget target = ModelTarget.parse(value.isString() ? value.stringValue() : null);
        if (target == null) {
            throw GatewayError.invalid("invalid_model", "Model must use provider/model format");
        }
        return target;
    }

    private static void validateRoute(String endpoint, ModelTarget target) {
        if (target.provider().equals("claude")) {
            throw GatewayError.invalid("provider_unsupported", "Claude is not supported by the gateway yet (T401)");
        }
        if (!target.supported()) {
            throw GatewayError.invalid("unknown_provider", "Unknown provider");
        }
        boolean offered = switch (endpoint) {
            case ChatRoutes.EMBEDDINGS -> Set.of(ModelTarget.QWEN, ModelTarget.OPENAI).contains(target.provider());
            case ChatRoutes.RERANK -> target.provider().equals(ModelTarget.QWEN);
            default -> true;
        };
        if (!offered) {
            throw GatewayError.invalid("provider_unsupported", "Provider does not support this endpoint");
        }
    }

    private JsonNode usage(byte[] body) {
        try {
            return json.readTree(body).path("usage");
        } catch (JacksonException ignored) {
            return null;
        }
    }

    static Long usageTokens(JsonNode usage) {
        if (usage == null) {
            return null;
        }
        Long total = tokenCount(usage.path("total_tokens"));
        if (total != null) {
            return total;
        }
        Long prompt = tokenCount(usage.path("prompt_tokens"));
        Long completion = tokenCount(usage.path("completion_tokens"));
        if (prompt == null) {
            return completion;
        }
        if (completion == null) {
            return prompt;
        }
        return prompt <= Long.MAX_VALUE - completion ? prompt + completion : null;
    }

    private static Long tokenCount(JsonNode node) {
        return node.isIntegralNumber() && node.canConvertToLong() && node.longValue() >= 0
                ? node.longValue() : null;
    }

    private static void token(LoggingEventBuilder event, JsonNode usage, String field, String key) {
        if (usage != null && usage.path(field).isIntegralNumber()) {
            event.addKeyValue(key, usage.path(field).longValue());
        }
    }
}
