package io.github.yitingzhiqi.trustscf.llmgateway;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.spi.LoggingEventBuilder;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

@RestController
final class ProxyController {

    private static final String CALLER_HEADER = "X-Caller-Id";
    private static final Pattern CALLER_ID = Pattern.compile("[A-Za-z0-9:._-]{1,64}");
    private static final Set<String> PROVIDERS = Set.of("qwen", "deepseek", "openai");
    private static final Logger log = LoggerFactory.getLogger(ProxyController.class);

    private final ProxyService proxy;
    private final JsonMapper json;
    private final int bodyLimit;

    ProxyController(ProxyService proxy, JsonMapper json, GatewayProperties properties) {
        this.proxy = proxy;
        this.json = json;
        this.bodyLimit = Math.toIntExact(properties.maxRequestBody().toBytes());
        if (bodyLimit < 1 || bodyLimit == Integer.MAX_VALUE) {
            throw new IllegalArgumentException("trustscf.llm-gateway.max-request-body must be between 1 and 2147483646 bytes");
        }
    }

    @PostMapping("/v1/chat/completions")
    void chat(HttpServletRequest request, HttpServletResponse response) throws IOException {
        handle("/chat/completions", request, response);
    }

    @PostMapping("/v1/embeddings")
    void embeddings(HttpServletRequest request, HttpServletResponse response) throws IOException {
        handle("/embeddings", request, response);
    }

    @PostMapping("/v1/reranks")
    void rerank(HttpServletRequest request, HttpServletResponse response) throws IOException {
        handle("/reranks", request, response);
    }

    private void handle(String endpoint, HttpServletRequest request, HttpServletResponse response) throws IOException {
        long start = System.nanoTime();
        String caller = null;
        String provider = null;
        String model = null;
        int status = 500;
        JsonNode usage = null;
        try {
            caller = callerId(request);
            ObjectNode body = readBody(request);
            ModelRoute route = modelRoute(body);
            validateRoute(endpoint, route.provider());
            provider = route.provider();
            model = route.model();
            if (body.path("stream").isBoolean() && body.path("stream").booleanValue()) {
                throw GatewayError.invalid("stream_unsupported", "Streaming is not supported");
            }
            body.put("model", model);

            ProxyService.Reply reply = proxy.forward(provider, endpoint, json.writeValueAsBytes(body));
            status = reply.status();
            usage = usage(reply.body());
            response.setStatus(status);
            if (reply.contentType() != null) {
                response.setHeader(HttpHeaders.CONTENT_TYPE, reply.contentType());
            }
            if (reply.retryAfter() != null) {
                response.setHeader(HttpHeaders.RETRY_AFTER, reply.retryAfter());
            }
            response.getOutputStream().write(reply.body());
        } catch (GatewayError error) {
            status = error.status();
            response.setStatus(status);
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            json.writeValue(response.getOutputStream(), Map.of("error",
                    Map.of("message", error.getMessage(), "type", error.type(), "code", error.code())));
        } finally {
            LoggingEventBuilder event = log.atInfo().addKeyValue("callerId", caller)
                    .addKeyValue("endpoint", "/v1" + endpoint).addKeyValue("provider", provider)
                    .addKeyValue("model", model).addKeyValue("status", status)
                    .addKeyValue("latencyMs", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
            token(event, usage, "prompt_tokens", "promptTokens");
            token(event, usage, "completion_tokens", "completionTokens");
            token(event, usage, "total_tokens", "totalTokens");
            event.log("LLM gateway request");
        }
    }

    private static String callerId(HttpServletRequest request) {
        var headers = request.getHeaders(CALLER_HEADER);
        if (headers.hasMoreElements()) {
            String id = headers.nextElement();
            if (!headers.hasMoreElements() && CALLER_ID.matcher(id).matches()) {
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

    private static ModelRoute modelRoute(ObjectNode body) {
        JsonNode value = body.path("model");
        String name = value.isString() ? value.stringValue() : "";
        int separator = name.indexOf('/');
        if (separator <= 0 || name.substring(separator + 1).isBlank()) {
            throw GatewayError.invalid("invalid_model", "Model must use provider/model format");
        }
        return new ModelRoute(name.substring(0, separator).toLowerCase(Locale.ROOT), name.substring(separator + 1));
    }

    private record ModelRoute(String provider, String model) {
    }

    private static void validateRoute(String endpoint, String provider) {
        if (provider.equals("claude")) {
            throw GatewayError.invalid("provider_unsupported", "Claude is not supported by the gateway yet (T401)");
        }
        if (!PROVIDERS.contains(provider)) {
            throw GatewayError.invalid("unknown_provider", "Unknown provider");
        }
        if (!endpoint.equals("/chat/completions") && !provider.equals("qwen")) {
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

    private static void token(LoggingEventBuilder event, JsonNode usage, String field, String key) {
        if (usage != null && usage.path(field).isIntegralNumber()) {
            event.addKeyValue(key, usage.path(field).longValue());
        }
    }
}
