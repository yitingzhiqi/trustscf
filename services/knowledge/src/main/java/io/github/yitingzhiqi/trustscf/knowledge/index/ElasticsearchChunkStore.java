package io.github.yitingzhiqi.trustscf.knowledge.index;

import io.github.yitingzhiqi.trustscf.knowledge.search.KeywordHit;
import io.github.yitingzhiqi.trustscf.knowledge.search.KeywordSearch;
import io.github.yitingzhiqi.trustscf.knowledge.search.SearchFilter;
import io.github.yitingzhiqi.trustscf.knowledge.search.StoredChunk;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Chunk text in Elasticsearch for BM25 (ADR-0016), through the plain REST API. Text fields use the built-in
 * {@code cjk} analyzer (overlapping two-character tokens for Chinese, no plugin needed); switching analyzers
 * later means a new index generation, rebuilt from the originals in S3 (ADR-0041). Every write uses
 * {@code refresh=wait_for}, so once a version is INDEXED its chunks are searchable.
 */
public class ElasticsearchChunkStore implements ChunkStore, KeywordSearch {

    private static final Logger log = LoggerFactory.getLogger(ElasticsearchChunkStore.class);
    private static final String ERROR = "ELASTICSEARCH_UNAVAILABLE";
    private static final MediaType NDJSON = MediaType.parseMediaType("application/x-ndjson");

    private final RestClient http;
    private final JsonMapper json;
    private final String index;
    private volatile boolean ready;

    /** @param http a client whose base URL is the Elasticsearch endpoint, with authentication already set */
    public ElasticsearchChunkStore(RestClient http, JsonMapper json, String index) {
        this.http = http;
        this.json = json;
        this.index = index;
    }

    @Override
    public String name() {
        return "elasticsearch";
    }

    public String index() {
        return index;
    }

    @Override
    public void ensureReady() {
        if (ready) {
            return;
        }
        try {
            HttpStatusCode status = http.head().uri("/{index}", index).exchange((req, res) -> res.getStatusCode());
            if (status.value() == 404) {
                create();
            } else if (status.is2xxSuccessful()) {
                addContextField();
            } else {
                throw new IndexUnavailableException(ERROR, "Elasticsearch answered " + status + " for index " + index,
                        null);
            }
        } catch (RestClientException e) {
            throw new IndexUnavailableException(ERROR, "Elasticsearch unreachable: " + e.getMessage(), e);
        }
        ready = true;
    }

    /** For searches: false when the index does not exist. Like in Milvus, a search never creates it (ADR-0041). */
    private boolean readable() {
        return ready || send(() -> http.head().uri("/{index}", index).exchange((req, res) -> {
            HttpStatusCode status = res.getStatusCode();
            if (!status.is2xxSuccessful() && status.value() != 404) {
                throw new IndexUnavailableException(ERROR, "Elasticsearch answered " + status + " for index " + index,
                        null);
            }
            return status.is2xxSuccessful();
        }));
    }

    static Map<String, Object> createRequest() {
        Map<String, Object> cjkText = Map.of("type", "text", "analyzer", "cjk");
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("chunk_id", Map.of("type", "keyword"));
        properties.put("doc_id", Map.of("type", "keyword"));
        properties.put("version", Map.of("type", "integer"));
        properties.put("seq", Map.of("type", "integer"));
        properties.put("doc_type", Map.of("type", "keyword"));
        properties.put("content_hash", Map.of("type", "keyword"));
        properties.put("title", cjkText);
        properties.put("section", cjkText);
        properties.put("text", cjkText);
        properties.put("context", cjkText);
        properties.put("start_offset", Map.of("type", "integer", "index", false));
        properties.put("end_offset", Map.of("type", "integer", "index", false));
        // One shard, no replica: a single-node cluster (deploy/compose) holding a few thousand chunks.
        return Map.of("settings", Map.of("number_of_shards", 1, "number_of_replicas", 0),
                "mappings", Map.of("dynamic", "strict", "properties", properties));
    }

    private void create() {
        try {
            http.put().uri("/{index}", index).body(createRequest()).retrieve().toBodilessEntity();
            log.info("Created Elasticsearch index {} (cjk analyzer)", index);
        } catch (HttpClientErrorException e) {
            // Another instance created it first.
            if (!e.getResponseBodyAsString().contains("resource_already_exists_exception")) {
                throw e;
            }
        }
    }

    /**
     * Indexes created before T208 lack the {@code context} field and are strict, so writing it would fail. Adding a
     * field to a mapping is allowed and idempotent; chunks written before keep an empty context until their
     * document is indexed again (ADR-0019).
     */
    private void addContextField() {
        var body = Map.of("properties", Map.of("context", Map.of("type", "text", "analyzer", "cjk")));
        http.put().uri("/{index}/_mapping", index).body(body).retrieve().toBodilessEntity();
    }

    @Override
    public void upsert(ChunkBatch batch) {
        if (batch.chunks().isEmpty()) {
            return;
        }
        StringBuilder ndjson = new StringBuilder();
        for (Chunk c : batch.chunks()) {
            ndjson.append(json.writeValueAsString(Map.of("index", Map.of("_index", index, "_id", c.chunkId()))))
                    .append('\n');
            Map<String, Object> doc = new LinkedHashMap<>();
            doc.put("chunk_id", c.chunkId());
            doc.put("doc_id", c.docId());
            doc.put("version", c.version());
            doc.put("seq", c.seq());
            doc.put("doc_type", batch.version().type().name());
            doc.put("content_hash", batch.version().contentHash());
            doc.put("title", batch.version().title());
            doc.put("section", c.section());
            doc.put("text", c.text());
            doc.put("context", batch.lead().text());
            doc.put("start_offset", c.startOffset());
            doc.put("end_offset", c.endOffset());
            ndjson.append(json.writeValueAsString(doc)).append('\n');
        }
        JsonNode response = send(() -> http.post().uri("/_bulk?refresh=wait_for").contentType(NDJSON)
                // Bytes, not a String: a String body without a charset would be sent as ISO-8859-1 and turn every
                // Chinese character into '?'.
                .body(ndjson.toString().getBytes(StandardCharsets.UTF_8)).retrieve().body(JsonNode.class));
        if (response == null || response.path("errors").asBoolean(true)) {
            throw new IndexUnavailableException(ERROR, "Elasticsearch bulk write failed: " + firstError(response),
                    null);
        }
    }

    private static String firstError(JsonNode response) {
        if (response == null) {
            return "empty answer";
        }
        for (JsonNode item : response.path("items")) {
            JsonNode error = item.path("index").path("error");
            if (!error.isMissingNode()) {
                return error.path("type").asString() + ": " + error.path("reason").asString();
            }
        }
        return "unknown";
    }

    @Override
    public void deleteFromSeq(String docId, int version, int fromSeq) {
        deleteByQuery(List.of(term("doc_id", docId), term("version", version),
                Map.of("range", Map.of("seq", Map.of("gte", fromSeq)))));
    }

    @Override
    public void deleteOlderThan(String docId, int version) {
        deleteByQuery(List.of(term("doc_id", docId), Map.of("range", Map.of("version", Map.of("lt", version)))));
    }

    @Override
    public void deleteVersion(String docId, int version) {
        deleteByQuery(List.of(term("doc_id", docId), term("version", version)));
    }

    @Override
    public void drop() {
        ready = false;
        send(() -> {
            http.delete().uri("/{index}?ignore_unavailable=true", index).retrieve().toBodilessEntity();
            return null;
        });
    }

    /**
     * BM25 over the chunk text, its section path, the document title (T205) and the document's opening (T208,
     * ADR-0019). {@code multi_match} treats the query as plain text, never as query syntax, so user input cannot
     * change the query's shape. Title and opening are weighted down because they are the same on every chunk of a
     * document: they pick the document, the text picks the clause.
     */
    @Override
    public List<KeywordHit> searchKeywords(String query, int limit, SearchFilter filter) {
        if (!readable()) {
            return List.of(); // nothing indexed yet
        }
        List<Map<String, Object>> filters = new ArrayList<>();
        if (filter.docType() != null) {
            filters.add(term("doc_type", filter.docType().name()));
        }
        if (!filter.docIds().isEmpty()) {
            filters.add(Map.of("terms", Map.of("doc_id", filter.docIds())));
        }
        var multiMatch = Map.of("multi_match", Map.of("query", query, "fields", List.of("text", "section", "title^0.5", "context^0.5")));
        var body = Map.of("size", limit, "query", Map.of("bool", Map.of("must", multiMatch, "filter", filters)));
        JsonNode response = send(() -> http.post().uri("/{index}/_search", index).body(body).retrieve()
                .body(JsonNode.class));
        List<KeywordHit> hits = new ArrayList<>();
        if (response != null) {
            for (JsonNode hit : response.path("hits").path("hits")) {
                hits.add(new KeywordHit(chunk(hit.path("_source")), hit.path("_score").asDouble()));
            }
        }
        return hits;
    }

    @Override
    public Map<String, StoredChunk> fetch(Collection<String> chunkIds) {
        Map<String, StoredChunk> found = new LinkedHashMap<>();
        if (chunkIds.isEmpty()) {
            return found;
        }
        if (!readable()) {
            return found;
        }
        var body = Map.of("ids", List.copyOf(chunkIds));
        JsonNode response = send(() -> http.post().uri("/{index}/_mget", index).body(body).retrieve()
                .body(JsonNode.class));
        if (response != null) {
            for (JsonNode doc : response.path("docs")) {
                if (doc.path("found").asBoolean(false)) {
                    StoredChunk c = chunk(doc.path("_source"));
                    found.put(c.chunkId(), c);
                }
            }
        }
        return found;
    }

    private static StoredChunk chunk(JsonNode s) {
        return new StoredChunk(s.path("chunk_id").asString(), s.path("doc_id").asString(), s.path("version").asInt(),
                s.path("seq").asInt(), s.path("doc_type").asString(), s.path("content_hash").asString(),
                s.path("title").asString(), s.path("section").asString(), s.path("text").asString(),
                s.path("start_offset").asInt(), s.path("end_offset").asInt(), s.path("context").asString(""));
    }

    private static Map<String, Object> term(String field, Object value) {
        return Map.of("term", Map.of(field, value));
    }

    private void deleteByQuery(List<Map<String, Object>> filters) {
        var body = Map.of("query", Map.of("bool", Map.of("filter", filters)));
        // conflicts=proceed: a concurrent re-index of the same ids must not abort the clean-up.
        JsonNode response = send(() -> http.post().uri("/{index}/_delete_by_query?refresh=true&conflicts=proceed",
                index).body(body).retrieve().body(JsonNode.class));
        if (response != null && !response.path("failures").isEmpty()) {
            throw new IndexUnavailableException(ERROR, "Elasticsearch delete failed: " + response.path("failures"),
                    null);
        }
    }

    private <T> T send(java.util.function.Supplier<T> call) {
        try {
            return call.get();
        } catch (RestClientException e) {
            throw new IndexUnavailableException(ERROR, "Elasticsearch call failed: " + e.getMessage(), e);
        }
    }
}
