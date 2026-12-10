package io.github.yitingzhiqi.trustscf.docdatagen;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Imports a document version through knowledge's {@code POST /api/knowledge/documents/{docId}/versions}. */
public final class KnowledgeImporter {

    /** What knowledge answered: the version it stored (or already had), and the anchor state. */
    public record Result(int status, int version, boolean created, String anchorKey, String anchorStatus,
            String contentHash) {
    }

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final URI baseUrl;

    public KnowledgeImporter(URI baseUrl) {
        this.baseUrl = baseUrl;
    }

    public Result importVersion(GeneratedDocument doc) {
        URI uri = URI.create(baseUrl + "/api/knowledge/documents/" + doc.docId() + "/versions?type=" + doc.type()
                + "&title=" + URLEncoder.encode(doc.title(), StandardCharsets.UTF_8));
        var request = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofSeconds(30))
                .header("Content-Type", "text/markdown; charset=UTF-8")
                .POST(HttpRequest.BodyPublishers.ofString(doc.markdown(), StandardCharsets.UTF_8))
                .build();
        HttpResponse<String> response;
        try {
            response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new IllegalStateException("knowledge not reachable at " + baseUrl + ": " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted", e);
        }
        if (response.statusCode() != 200 && response.statusCode() != 201) {
            throw new IllegalStateException("knowledge refused " + doc.docId() + " v" + doc.version() + ": HTTP "
                    + response.statusCode() + " " + response.body());
        }
        JsonNode body = JSON.readTree(response.body());
        return new Result(response.statusCode(), body.path("version").asInt(), body.path("created").asBoolean(),
                body.path("anchorKey").asString(), body.path("anchorStatus").asString(),
                body.path("contentHash").asString());
    }
}
