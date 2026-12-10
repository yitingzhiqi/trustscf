package io.github.yitingzhiqi.trustscf.rageval;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Calls knowledge's {@code POST /api/knowledge/search} and {@code POST /api/knowledge/answer} (T205, T206). */
public class KnowledgeClient {

    /** A response and how long it took, measured here (network included). */
    public record Timed(int status, JsonNode body, long millis) {
    }

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final URI baseUrl;

    public KnowledgeClient(URI baseUrl) {
        this.baseUrl = baseUrl;
    }

    public Timed search(String query, int topK) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("query", query);
        body.put("topK", topK);
        // Every route's candidates with ranks and scores (T209), so each route's recall is measured on its own.
        body.put("debug", true);
        return post("/api/knowledge/search", body);
    }

    /** The chunk list of one version ({@code GET .../versions/{v}/chunks}), to find which chunks hold an answer. */
    public Timed chunks(String docId, int version) {
        var request = HttpRequest.newBuilder(URI.create(baseUrl + "/api/knowledge/documents/"
                        + URLEncoder.encode(docId, StandardCharsets.UTF_8) + "/versions/" + version + "/chunks"))
                .timeout(Duration.ofSeconds(60)).GET().build();
        return send(request);
    }

    public Timed answer(String question) {
        return post("/api/knowledge/answer", Map.of("question", question));
    }

    private Timed post(String path, Object body) {
        var request = HttpRequest.newBuilder(URI.create(baseUrl + path))
                .timeout(Duration.ofSeconds(120))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body), StandardCharsets.UTF_8))
                .build();
        return send(request);
    }

    private Timed send(HttpRequest request) {
        long start = System.nanoTime();
        HttpResponse<String> response;
        try {
            response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new IllegalStateException("knowledge not reachable at " + baseUrl + ": " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted", e);
        }
        long millis = Duration.ofNanos(System.nanoTime() - start).toMillis();
        JsonNode parsed;
        try {
            parsed = JSON.readTree(response.body());
        } catch (RuntimeException e) {
            parsed = JSON.createObjectNode().put("raw", response.body());
        }
        return new Timed(response.statusCode(), parsed, millis);
    }
}
