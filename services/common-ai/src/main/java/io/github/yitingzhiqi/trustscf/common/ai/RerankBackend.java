package io.github.yitingzhiqi.trustscf.common.ai;

import io.github.yitingzhiqi.trustscf.common.ai.ModelClientException.Kind;
import java.io.IOException;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Qwen text rerank through DashScope's OpenAI-style {@code POST <base>/reranks} (ADR-0007). Spring AI has no
 * rerank model, so this is plain JDK HTTP; the request and error handling follow the rest of this module: the
 * key only goes into the Authorization header, and the vendor's error body is never copied into an exception.
 * No retries: reranking sits on an interactive search path whose caller falls back to the unreranked order.
 */
final class RerankBackend {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    /** llm-gateway names the model that really answered, {@code <provider>/<model>} (ADR-0023). */
    private static final String SERVED_MODEL = "X-Gateway-Served-Model";

    private final ModelProvider provider;
    private final HttpClient http;
    private final URI endpoint;
    private final String apiKey;
    private final String modelName;
    private final String requestModel;
    private final Duration timeout;
    private final String callerId;

    RerankBackend(ModelProvider provider, String baseUrl, String apiKey, String modelName, Duration timeout,
            String callerId) {
        this.provider = provider;
        this.endpoint = URI.create(stripSlash(baseUrl) + "/reranks");
        this.apiKey = apiKey;
        this.modelName = modelName;
        this.requestModel = callerId == null ? modelName : provider.name().toLowerCase(Locale.ROOT) + "/" + modelName;
        this.timeout = timeout;
        this.callerId = callerId;
        // The vendor SDKs (OkHttp) honour the JVM's proxy settings; a bare JDK client would not.
        this.http = HttpClient.newBuilder().connectTimeout(timeout).proxy(ProxySelector.getDefault()).build();
    }

    ModelProvider provider() {
        return provider;
    }

    RerankResult call(RerankRequest request) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", requestModel);
        body.put("query", request.query());
        body.put("documents", request.documents());
        body.put("top_n", request.topN() != null ? Math.min(request.topN(), request.documents().size())
                : request.documents().size());
        HttpRequest.Builder httpRequest = HttpRequest.newBuilder(endpoint)
                .timeout(timeout)
                .header("Authorization", "Bearer " + apiKey)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(JSON.writeValueAsBytes(body)));
        if (callerId != null) {
            httpRequest.header("X-Caller-Id", callerId);
        }
        HttpResponse<byte[]> response;
        try {
            response = http.send(httpRequest.build(), HttpResponse.BodyHandlers.ofByteArray());
        } catch (IOException e) {
            throw new ModelClientException(Kind.UNAVAILABLE, provider, 0,
                    "network failure or timeout (" + e.getClass().getSimpleName() + ")", ErrorTranslator.scrub(e));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ModelClientException(Kind.UNAVAILABLE, provider, 0, "interrupted", null);
        }
        if (response.statusCode() != 200) {
            throw ErrorTranslator.forStatus(provider, response.statusCode(), "rerank", null);
        }
        Served served = served(response.headers().firstValue(SERVED_MODEL).orElse(null));
        return parse(response.body(), request.documents().size(), served);
    }

    private record Served(ModelProvider provider, String model) {
    }

    /** Only believed from the gateway; a vendor called directly is the one that was asked. */
    private Served served(String header) {
        int slash = callerId == null || header == null ? -1 : header.indexOf('/');
        if (slash > 0) {
            for (ModelProvider candidate : ModelProvider.values()) {
                if (candidate.name().equalsIgnoreCase(header.substring(0, slash))) {
                    return new Served(candidate, header.substring(slash + 1));
                }
            }
        }
        return new Served(provider, modelName);
    }

    private RerankResult parse(byte[] raw, int documents, Served served) {
        JsonNode root;
        try {
            root = JSON.readTree(new String(raw, StandardCharsets.UTF_8));
        } catch (JacksonException e) {
            throw invalid("unreadable response");
        }
        JsonNode results = root.path("results");
        if (!results.isArray() || results.isEmpty()) {
            throw invalid("no results");
        }
        List<RerankResult.Ranked> ranked = new ArrayList<>(results.size());
        boolean[] seen = new boolean[documents];
        for (JsonNode r : results) {
            int index = r.path("index").asInt(-1);
            JsonNode score = r.path("relevance_score");
            if (index < 0 || index >= documents || seen[index] || !score.isNumber()) {
                throw invalid("bad result entry");
            }
            seen[index] = true;
            ranked.add(new RerankResult.Ranked(index, score.asDouble()));
        }
        ranked.sort(Comparator.comparingDouble(RerankResult.Ranked::score).reversed()
                .thenComparingInt(RerankResult.Ranked::index));
        int tokens = root.path("usage").path("total_tokens").asInt(0);
        return new RerankResult(ranked, served.provider(), served.model(), new TokenUsage(Math.max(tokens, 0), 0), null);
    }

    private ModelClientException invalid(String why) {
        return new ModelClientException(Kind.INVALID_RESPONSE, provider, 0, why, null);
    }

    private static String stripSlash(String url) {
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }
}
