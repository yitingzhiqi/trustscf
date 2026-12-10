package io.github.yitingzhiqi.trustscf.knowledge.search;

import io.github.yitingzhiqi.trustscf.common.ai.EmbeddingRequest;
import io.github.yitingzhiqi.trustscf.common.ai.ModelClient;
import io.github.yitingzhiqi.trustscf.common.ai.ModelClientException;
import io.github.yitingzhiqi.trustscf.common.ai.RerankRequest;
import io.github.yitingzhiqi.trustscf.common.ai.RerankResult;
import io.github.yitingzhiqi.trustscf.knowledge.index.IndexUnavailableException;
import io.github.yitingzhiqi.trustscf.knowledge.search.RrfFusion.Fused;
import io.github.yitingzhiqi.trustscf.knowledge.search.SearchResult.Degradation;
import io.github.yitingzhiqi.trustscf.knowledge.search.SearchResult.Stage;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Hybrid retrieval (T205, ADR-0007): the query is embedded and searched in Milvus while Elasticsearch runs BM25
 * on the same text; both lists are fused with RRF, hits of versions that are no longer the indexed one are
 * dropped, and the best fused chunks are reranked by the model.
 *
 * <p>Degrades instead of failing where it can: without the vector side (no model key, model or Milvus down) it
 * returns BM25 results; without the reranker it keeps the RRF order. Elasticsearch holds the chunk text, so when
 * it is down there is nothing to return and the search fails. The query text is never logged.
 */
public class HybridSearchService implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(HybridSearchService.class);

    private final VectorSearch vectors;
    private final KeywordSearch keywords;
    private final IndexedVersions indexed;
    private final ModelClient model;
    private final SearchProperties properties;
    private final int dimensions;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

    /** Which version of each document is currently searchable (the INDEXED one in the database). */
    @FunctionalInterface
    public interface IndexedVersions {
        Map<String, Integer> of(Set<String> docIds);
    }

    public HybridSearchService(VectorSearch vectors, KeywordSearch keywords, IndexedVersions indexed,
            ModelClient model, SearchProperties properties, int dimensions) {
        this.vectors = vectors;
        this.keywords = keywords;
        this.indexed = indexed;
        this.model = model;
        this.properties = properties;
        this.dimensions = dimensions;
    }

    public SearchProperties properties() {
        return properties;
    }

    /**
     * @param query non-blank, at most {@link SearchProperties#maxQueryChars()} characters
     * @param topK 1 to {@link SearchProperties#maxTopK()}
     * @throws IllegalArgumentException for a bad query or topK
     * @throws SearchUnavailableException when Elasticsearch cannot be reached
     */
    public SearchResult search(String query, int topK, SearchFilter filter) {
        if (query == null || query.isBlank()) {
            throw new IllegalArgumentException("query must not be blank");
        }
        String q = query.strip();
        if (q.length() > properties.maxQueryChars()) {
            throw new IllegalArgumentException("query is longer than " + properties.maxQueryChars() + " characters");
        }
        if (topK < 1 || topK > properties.maxTopK()) {
            throw new IllegalArgumentException("topK must be between 1 and " + properties.maxTopK());
        }
        long start = System.nanoTime();
        List<Degradation> degraded = new ArrayList<>();

        // A plain executor Future, not CompletableFuture: cancelling it interrupts the running task, so a search
        // that gave up on the vector side does not leave model calls and retries running behind it.
        Future<List<VectorHit>> vectorSide = executor.submit(() -> vectorSearch(q, filter));
        List<KeywordHit> keywordHits;
        try {
            keywordHits = keywords.searchKeywords(q, properties.candidates(), filter);
        } catch (IndexUnavailableException e) {
            vectorSide.cancel(true);
            throw new SearchUnavailableException("keyword search failed: " + e.errorCode(), e);
        }
        List<VectorHit> vectorHits = awaitVectors(vectorSide, properties.vectorTimeout(), degraded);

        List<Fused> fused = RrfFusion.fuse(properties.rrfK(),
                vectorHits.stream().map(VectorHit::chunkId).toList(),
                keywordHits.stream().map(h -> h.chunk().chunkId()).toList());

        // ADR-0016 fence: a chunk of a superseded version can survive a lost-lease race; only the version the
        // database marks INDEXED may be returned.
        Map<String, Version> versions = new HashMap<>();
        vectorHits.forEach(h -> versions.putIfAbsent(h.chunkId(), new Version(h.docId(), h.version())));
        keywordHits.forEach(h -> versions.put(h.chunk().chunkId(), new Version(h.chunk().docId(), h.chunk().version())));
        Set<String> docIds = new LinkedHashSet<>();
        versions.values().forEach(v -> docIds.add(v.docId()));
        Map<String, Integer> current = docIds.isEmpty() ? Map.of() : indexed.of(docIds);
        List<Fused> live = fused.stream().filter(f -> {
            Version v = versions.get(f.chunkId());
            return current.containsKey(v.docId()) && current.get(v.docId()) == v.version();
        }).toList();
        int stale = fused.size() - live.size();

        boolean rerank = properties.rerank().enabled();
        Map<String, StoredChunk> chunks = new HashMap<>();
        keywordHits.forEach(h -> chunks.put(h.chunk().chunkId(), h.chunk()));
        List<Fused> window = window(live, rerank ? properties.rerank().candidates() : topK, chunks);

        List<SearchHit> hits = new ArrayList<>();
        boolean reranked = false;
        if (rerank && !window.isEmpty()) {
            RerankResult r = rerank(q, window, chunks, topK, degraded);
            if (r != null) {
                reranked = true;
                for (RerankResult.Ranked ranked : r.results()) {
                    if (hits.size() == topK) {
                        break;
                    }
                    Fused f = window.get(ranked.index());
                    hits.add(hit(hits.size() + 1, f, chunks.get(f.chunkId()), ranked.score()));
                }
            }
        }
        if (!reranked) {
            for (Fused f : window) {
                if (hits.size() == topK) {
                    break;
                }
                hits.add(hit(hits.size() + 1, f, chunks.get(f.chunkId()), null));
            }
        }
        log.info("knowledge search queryChars={} vectorHits={} keywordHits={} fused={} stale={} reranked={} "
                        + "returned={} degraded={} tookMs={}", q.length(), vectorHits.size(), keywordHits.size(),
                fused.size(), stale, reranked, hits.size(), degraded, (System.nanoTime() - start) / 1_000_000);
        return new SearchResult(hits, reranked, degraded, stale);
    }

    private record Version(String docId, int version) {
    }

    @Override
    public void close() {
        executor.shutdownNow();
    }

    private List<VectorHit> vectorSearch(String query, SearchFilter filter) {
        float[] vector = model.embed(new EmbeddingRequest(List.of(query), dimensions)).vectors().getFirst();
        return vectors.searchVectors(vector, properties.candidates(), filter);
    }

    private static List<VectorHit> awaitVectors(Future<List<VectorHit>> future, Duration timeout,
            List<Degradation> degraded) {
        String reason;
        try {
            return future.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            future.cancel(true);
            reason = "TIMEOUT";
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            future.cancel(true);
            reason = "INTERRUPTED";
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof ModelClientException m) {
                reason = "MODEL_" + m.kind();
            } else if (cause instanceof IndexUnavailableException i) {
                reason = i.errorCode();
            } else if (cause instanceof RuntimeException r) {
                throw r;
            } else {
                throw new IllegalStateException(cause);
            }
        }
        log.warn("knowledge search without vectors: {}", reason);
        degraded.add(new Degradation(Stage.VECTOR, reason));
        return List.of();
    }

    /**
     * The best {@code size} fused hits that have text. Keyword hits already carry their chunk; vector-only hits
     * are fetched from Elasticsearch. A vector-only hit whose chunk is gone (deleted between the two searches)
     * is skipped and the next fused hit takes its place, so the window is only short when candidates run out.
     */
    private List<Fused> window(List<Fused> live, int size, Map<String, StoredChunk> chunks) {
        List<Fused> window = new ArrayList<>(size);
        int next = 0;
        while (window.size() < size && next < live.size()) {
            List<Fused> batch = live.subList(next, Math.min(live.size(), next + size - window.size()));
            next += batch.size();
            List<String> missing = batch.stream().map(Fused::chunkId).filter(id -> !chunks.containsKey(id)).toList();
            if (!missing.isEmpty()) {
                try {
                    chunks.putAll(keywords.fetch(missing));
                } catch (IndexUnavailableException e) {
                    throw new SearchUnavailableException("chunk lookup failed: " + e.errorCode(), e);
                }
            }
            batch.stream().filter(f -> chunks.containsKey(f.chunkId())).forEach(window::add);
        }
        return window;
    }

    private RerankResult rerank(String query, List<Fused> window, Map<String, StoredChunk> chunks, int topK,
            List<Degradation> degraded) {
        List<String> texts = window.stream().map(f -> rerankText(chunks.get(f.chunkId()))).toList();
        try {
            return model.rerank(new RerankRequest(query, texts, topK));
        } catch (ModelClientException e) {
            log.warn("knowledge search without rerank: {}", e.kind());
            degraded.add(new Degradation(Stage.RERANK, "MODEL_" + e.kind()));
            return null;
        }
    }

    /** Title and section give the reranker the context the chunk text alone lacks (e.g. which clause). */
    static String rerankText(StoredChunk c) {
        List<String> heading = new ArrayList<>();
        if (c.title() != null && !c.title().isBlank()) {
            heading.add(c.title());
        }
        if (c.section() != null && !c.section().isBlank()) {
            heading.add(c.section());
        }
        return heading.isEmpty() ? c.text() : String.join(" / ", heading) + "\n" + c.text();
    }

    private static SearchHit hit(int rank, Fused f, StoredChunk c, Double rerankScore) {
        return new SearchHit(rank, c.chunkId(), c.docId(), c.version(), c.seq(), c.docType(), c.title(), c.section(),
                c.text(), c.startOffset(), c.endOffset(), c.contentHash(), f.score(), rerankScore, f.vectorRank(),
                f.keywordRank());
    }
}
