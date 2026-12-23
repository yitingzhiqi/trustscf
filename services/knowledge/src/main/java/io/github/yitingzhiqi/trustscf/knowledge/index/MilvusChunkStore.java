package io.github.yitingzhiqi.trustscf.knowledge.index;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import io.github.yitingzhiqi.trustscf.knowledge.search.SearchFilter;
import io.github.yitingzhiqi.trustscf.knowledge.search.VectorHit;
import io.github.yitingzhiqi.trustscf.knowledge.search.VectorSearch;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import tools.jackson.databind.JsonNode;

/**
 * Chunk vectors in Milvus through its RESTful API v2 (ADR-0016: plain HTTP, no SDK). One collection per
 * index generation (ADR-0041), primary key {@code chunk_id}, HNSW index with cosine similarity. Milvus answers
 * HTTP 200 for most failures and puts the outcome in {@code code}; anything but 0 is a failure here.
 */
public class MilvusChunkStore implements ChunkStore, VectorSearch {

    private static final Logger log = LoggerFactory.getLogger(MilvusChunkStore.class);
    private static final String ERROR = "MILVUS_UNAVAILABLE";

    private final RestClient http;
    private final String collection;
    private final int dimensions;
    private volatile boolean ready;

    /** @param http a client whose base URL is the Milvus endpoint, with the token header already set if any */
    public MilvusChunkStore(RestClient http, String collection, int dimensions) {
        this.http = http;
        this.collection = collection;
        this.dimensions = dimensions;
    }

    @Override
    public String name() {
        return "milvus";
    }

    public String collection() {
        return collection;
    }

    @Override
    public void ensureReady() {
        if (ready) {
            return;
        }
        if (!call("/v2/vectordb/collections/has", Map.of("collectionName", collection)).path("data")
                .path("has").asBoolean(false)) {
            try {
                call("/v2/vectordb/collections/create", createRequest());
                log.info("Created Milvus collection {} ({} dimensions, HNSW, COSINE)", collection, dimensions);
            } catch (IndexUnavailableException e) {
                // Another instance may have created it first; only fail if it still does not exist.
                if (!call("/v2/vectordb/collections/has", Map.of("collectionName", collection)).path("data")
                        .path("has").asBoolean(false)) {
                    throw e;
                }
            }
        }
        // Searches and deletes by filter need the collection loaded; loading a loaded collection is a no-op.
        call("/v2/vectordb/collections/load", Map.of("collectionName", collection));
        ready = true;
    }

    /**
     * For searches: false when the collection does not exist. A search never creates it, or one that is late could
     * bring back the collection of a dropped generation (ADR-0041).
     */
    private boolean readable() {
        if (!ready) {
            if (!call("/v2/vectordb/collections/has", Map.of("collectionName", collection)).path("data")
                    .path("has").asBoolean(false)) {
                return false;
            }
            call("/v2/vectordb/collections/load", Map.of("collectionName", collection));
            ready = true;
        }
        return true;
    }

    Map<String, Object> createRequest() {
        List<Map<String, Object>> fields = List.of(
                field("chunk_id", "VarChar", Map.of("max_length", 128), true),
                field("doc_id", "VarChar", Map.of("max_length", 48), false),
                field("version", "Int32", null, false),
                field("seq", "Int32", null, false),
                field("doc_type", "VarChar", Map.of("max_length", 16), false),
                field("vector", "FloatVector", Map.of("dim", dimensions), false));
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("collectionName", collection);
        request.put("schema", Map.of("autoId", false, "enableDynamicField", false, "fields", fields));
        request.put("indexParams", List.of(Map.of("fieldName", "vector", "indexName", "vector", "metricType",
                "COSINE", "indexType", "HNSW", "params", Map.of("M", 16, "efConstruction", 200))));
        // Strong: a search right after indexing sees the new chunks. The corpus is small, the wait is short.
        request.put("params", Map.of("consistencyLevel", "Strong"));
        return request;
    }

    private static Map<String, Object> field(String name, String type, Map<String, Object> params, boolean primary) {
        Map<String, Object> f = new LinkedHashMap<>();
        f.put("fieldName", name);
        f.put("dataType", type);
        if (primary) {
            f.put("isPrimary", true);
        }
        if (params != null) {
            f.put("elementTypeParams", params);
        }
        return f;
    }

    @Override
    public void upsert(ChunkBatch batch) {
        if (batch.chunks().isEmpty()) {
            return;
        }
        List<Map<String, Object>> rows = new ArrayList<>(batch.chunks().size());
        for (int i = 0; i < batch.chunks().size(); i++) {
            Chunk c = batch.chunks().get(i);
            float[] vector = batch.vectors().get(i);
            if (vector.length != dimensions) {
                throw new IllegalArgumentException("expected " + dimensions + " dimensions, got " + vector.length);
            }
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("chunk_id", c.chunkId());
            row.put("doc_id", c.docId());
            row.put("version", c.version());
            row.put("seq", c.seq());
            row.put("doc_type", batch.version().type().name());
            row.put("vector", vector);
            rows.add(row);
        }
        call("/v2/vectordb/entities/upsert", Map.of("collectionName", collection, "data", rows));
    }

    @Override
    public void deleteFromSeq(String docId, int version, int fromSeq) {
        delete("doc_id == \"" + docId + "\" and version == " + version + " and seq >= " + fromSeq);
    }

    @Override
    public void deleteOlderThan(String docId, int version) {
        delete("doc_id == \"" + docId + "\" and version < " + version);
    }

    @Override
    public void deleteVersion(String docId, int version) {
        delete("doc_id == \"" + docId + "\" and version == " + version);
    }

    @Override
    public void drop() {
        ready = false;
        if (call("/v2/vectordb/collections/has", Map.of("collectionName", collection)).path("data")
                .path("has").asBoolean(false)) {
            call("/v2/vectordb/collections/drop", Map.of("collectionName", collection));
        }
    }

    /**
     * Cosine search over the HNSW index (T205). {@code ef} is the HNSW search breadth: it must be at least the
     * limit, and a little above it buys recall for almost no time on a corpus this size.
     */
    @Override
    public List<VectorHit> searchVectors(float[] vector, int limit, SearchFilter filter) {
        if (vector.length != dimensions) {
            throw new IllegalArgumentException("expected " + dimensions + " dimensions, got " + vector.length);
        }
        if (!readable()) {
            return List.of(); // nothing indexed yet
        }
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("collectionName", collection);
        request.put("data", List.of(vector));
        request.put("annsField", "vector");
        request.put("limit", limit);
        String expr = filterExpression(filter);
        if (!expr.isEmpty()) {
            request.put("filter", expr);
        }
        request.put("outputFields", List.of("chunk_id", "doc_id", "version"));
        request.put("searchParams", Map.of("params", Map.of("ef", Math.max(64, limit * 2))));
        List<VectorHit> hits = new ArrayList<>();
        for (JsonNode n : call("/v2/vectordb/entities/search", request).path("data")) {
            hits.add(new VectorHit(n.path("chunk_id").asString(), n.path("doc_id").asString(),
                    n.path("version").asInt(), n.path("distance").asDouble()));
        }
        return hits;
    }

    /** Ids were validated by {@link SearchFilter} and the type is an enum, so nothing here can break out. */
    static String filterExpression(SearchFilter filter) {
        List<String> parts = new ArrayList<>();
        if (filter.docType() != null) {
            parts.add("doc_type == \"" + filter.docType().name() + "\"");
        }
        if (!filter.docIds().isEmpty()) {
            parts.add("doc_id in [" + String.join(", ", filter.docIds().stream().map(id -> "\"" + id + "\"").toList())
                    + "]");
        }
        return String.join(" and ", parts);
    }

    /** The doc id is validated against {@code [a-z0-9][a-z0-9-]*} before it gets here, so it cannot break out. */
    private void delete(String filter) {
        call("/v2/vectordb/entities/delete", Map.of("collectionName", collection, "filter", filter));
    }

    JsonNode call(String path, Object body) {
        JsonNode response;
        try {
            response = http.post().uri(path).body(body).retrieve().body(JsonNode.class);
        } catch (RestClientException e) {
            throw new IndexUnavailableException(ERROR, "Milvus " + path + " failed: " + e.getMessage(), e);
        }
        if (response == null || response.path("code").asInt(-1) != 0) {
            String detail = response == null ? "empty answer"
                    : "code " + response.path("code").asString() + ": " + response.path("message").asString();
            throw new IndexUnavailableException(ERROR, "Milvus " + path + " refused: " + detail, null);
        }
        return response;
    }
}
