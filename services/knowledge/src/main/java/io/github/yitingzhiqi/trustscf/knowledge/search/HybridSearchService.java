package io.github.yitingzhiqi.trustscf.knowledge.search;

import io.github.yitingzhiqi.trustscf.common.ai.EmbeddingModelId;
import io.github.yitingzhiqi.trustscf.common.ai.EmbeddingRequest;
import io.github.yitingzhiqi.trustscf.common.ai.ModelClient;
import io.github.yitingzhiqi.trustscf.common.ai.ModelClientException;
import io.github.yitingzhiqi.trustscf.common.ai.ModelProvider;
import io.github.yitingzhiqi.trustscf.common.ai.RerankRequest;
import io.github.yitingzhiqi.trustscf.common.ai.RerankResult;
import io.github.yitingzhiqi.trustscf.knowledge.index.IndexUnavailableException;
import io.github.yitingzhiqi.trustscf.knowledge.index.ModelPauses;
import io.github.yitingzhiqi.trustscf.knowledge.index.VectorSide;
import io.github.yitingzhiqi.trustscf.knowledge.search.RrfFusion.Fused;
import io.github.yitingzhiqi.trustscf.knowledge.search.SearchResult.Degradation;
import io.github.yitingzhiqi.trustscf.knowledge.search.SearchResult.Stage;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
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
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Hybrid retrieval (T205, ADR-0007): the query is embedded and searched in Milvus while Elasticsearch runs BM25
 * on the same text; both lists are fused with RRF, hits of versions that are no longer the indexed one are
 * dropped, and the best fused chunks are reranked by the model.
 *
 * <p>Degrades instead of failing where it can: with a backup embedding model it switches to that (ADR-0047); without the vector side (no model key, model or Milvus down) it
 * returns BM25 results; without the reranker it keeps the RRF order. Elasticsearch holds the chunk text, so when
 * it is down there is nothing to return and the search fails. The query text is never logged.
 */
public class HybridSearchService implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(HybridSearchService.class);

    private final Supplier<SearchIndex> activeIndex;
    private final ModelClient model;
    private final SearchProperties properties;
    private final ModelPauses pauses;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

    /** Which version of each document is currently searchable (the INDEXED one in the database). */
    @FunctionalInterface
    public interface IndexedVersions {
        Map<String, Integer> of(Set<String> docIds);
    }

    /**
     * The index generation that answers searches (ADR-0041).
     *
     * @param vectors its vector collections, the primary first
     * @param dimensions vector size it was built with; the query is embedded with the same size
     */
    public record SearchIndex(int generation, List<VectorRoute> vectors, KeywordSearch keywords, IndexedVersions indexed,
            int dimensions) {
    }

    /** One vector collection; only a query vector of the same model can be searched in it (ADR-0047). */
    public record VectorRoute(VectorSide side, EmbeddingModelId model, VectorSearch search) {
    }

    /** @param activeIndex asked once per search, so one search never mixes two generations */
    public HybridSearchService(Supplier<SearchIndex> activeIndex, ModelClient model, SearchProperties properties,
            ModelPauses pauses) {
        this.activeIndex = activeIndex;
        this.model = model;
        this.properties = properties;
        this.pauses = pauses;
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
        return search(query, topK, filter, false);
    }

    /**
     * @param debug also return every route's candidates with their ranks and scores ({@link SearchResult.Debug}),
     *              so an evaluation can measure each route on its own (T209)
     */
    public SearchResult search(String query, int topK, SearchFilter filter, boolean debug) {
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
        SearchIndex index = activeIndex.get();

        // A plain executor Future, not CompletableFuture: cancelling it interrupts the running task, so a search
        // that gave up on the vector side does not leave model calls and retries running behind it.
        Future<VectorResult> vectorSide = executor.submit(() -> vectorSearch(index, q, filter));
        List<KeywordHit> keywordHits;
        try {
            keywordHits = index.keywords().searchKeywords(q, properties.candidates(), filter);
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
        Map<String, Integer> current = docIds.isEmpty() ? Map.of() : index.indexed().of(docIds);
        List<Fused> live = fused.stream().filter(f -> {
            Version v = versions.get(f.chunkId());
            return current.containsKey(v.docId()) && current.get(v.docId()) == v.version();
        }).toList();
        int stale = fused.size() - live.size();

        boolean rerank = properties.rerank().enabled();
        Map<String, StoredChunk> chunks = new HashMap<>();
        keywordHits.forEach(h -> chunks.put(h.chunk().chunkId(), h.chunk()));
        List<Fused> window = window(index.keywords(), live, rerank ? properties.rerank().candidates() : topK, chunks);

        List<SearchHit> hits = new ArrayList<>();
        List<SearchResult.Reranked> rerankDebug = new ArrayList<>();
        boolean reranked = false;
        if (rerank && !window.isEmpty()) {
            List<Scored> scored = rerank(q, window, chunks, degraded);
            if (scored != null) {
                reranked = true;
                for (Scored s : scored) {
                    rerankDebug.add(new SearchResult.Reranked(s.fused().chunkId(), s.chunkScore(), s.documentScore(),
                            s.combined()));
                    if (hits.size() < topK) {
                        hits.add(hit(hits.size() + 1, s.fused(), chunks.get(s.fused().chunkId()), s.chunkScore(),
                                s.documentScore()));
                    }
                }
            }
        }
        if (!reranked) {
            for (Fused f : window) {
                if (hits.size() == topK) {
                    break;
                }
                hits.add(hit(hits.size() + 1, f, chunks.get(f.chunkId()), null, null));
            }
        }
        log.info("knowledge search generation={} queryChars={} vectorHits={} keywordHits={} fused={} stale={} reranked={} "
                        + "returned={} degraded={} tookMs={}", index.generation(), q.length(), vectorHits.size(), keywordHits.size(),
                fused.size(), stale, reranked, hits.size(), degraded, (System.nanoTime() - start) / 1_000_000);
        SearchResult.Debug debugView = null;
        if (debug) {
            List<SearchResult.RouteHit> vectorView = new ArrayList<>();
            for (int i = 0; i < vectorHits.size(); i++) {
                vectorView.add(new SearchResult.RouteHit(i + 1, vectorHits.get(i).chunkId(), vectorHits.get(i).score()));
            }
            List<SearchResult.RouteHit> keywordView = new ArrayList<>();
            for (int i = 0; i < keywordHits.size(); i++) {
                keywordView.add(new SearchResult.RouteHit(i + 1, keywordHits.get(i).chunk().chunkId(),
                        keywordHits.get(i).score()));
            }
            Set<String> liveIds = new HashSet<>();
            live.forEach(f -> liveIds.add(f.chunkId()));
            List<SearchResult.FusedHit> fusedView = fused.stream().map(f -> new SearchResult.FusedHit(f.chunkId(),
                    f.score(), f.vectorRank(), f.keywordRank(), !liveIds.contains(f.chunkId()))).toList();
            debugView = new SearchResult.Debug(vectorView, keywordView, fusedView, rerankDebug);
        }
        return new SearchResult(hits, reranked, degraded, stale, debugView);
    }

    private record Version(String docId, int version) {
    }

    @Override
    public void close() {
        executor.shutdownNow();
    }

    /** @param primaryFailure why the primary collection was not used, or null when it was */
    private record VectorResult(List<VectorHit> hits, String primaryFailure) {
    }

    /**
     * Embeds the query and searches the collection of the same model. When the primary model fails, takes too long or
     * is paused after a recent failure, the backup model and its collection do it. A paused model still comes last,
     * in case the other one fails too.
     */
    private VectorResult vectorSearch(SearchIndex index, String query, SearchFilter filter)
            throws InterruptedException {
        List<VectorRoute> routes = index.vectors().stream()
                .sorted(Comparator.comparing((VectorRoute r) -> pauses.paused(r.model()))).toList();
        String primaryFailure = "MODEL_PAUSED";
        for (int i = 0; ; i++) {
            VectorRoute route = routes.get(i);
            boolean last = i == routes.size() - 1;
            float[] vector;
            try {
                vector = last ? embed(index, route, query) : embedInTime(index, route, query);
                pauses.succeeded(route.model());
            } catch (ModelClientException e) {
                pauses.failed(route.model());
                if (last) {
                    throw e;
                }
                if (route.side() == VectorSide.PRIMARY) {
                    primaryFailure = "MODEL_" + e.kind();
                }
                continue;
            }
            return new VectorResult(route.search().searchVectors(vector, properties.candidates(), filter),
                    route.side() == VectorSide.PRIMARY ? null : primaryFailure);
        }
    }

    private float[] embed(SearchIndex index, VectorRoute route, String query) {
        return model.embed(new EmbeddingRequest(List.of(query), index.dimensions(), route.model())).vectors()
                .getFirst();
    }

    /** As {@link #embed}, but gives up early enough to leave time for the backup. */
    private float[] embedInTime(SearchIndex index, VectorRoute route, String query) throws InterruptedException {
        Future<float[]> call = executor.submit(() -> embed(index, route, query));
        try {
            return call.get(properties.backupAfter().toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            throw new ModelClientException(ModelClientException.Kind.UNAVAILABLE, route.model().provider(), 0,
                    "no vector within " + properties.backupAfter(), null);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof RuntimeException r) {
                throw r;
            }
            throw new IllegalStateException(e.getCause());
        } finally {
            call.cancel(true);
        }
    }

    private static List<VectorHit> awaitVectors(Future<VectorResult> future, Duration timeout,
            List<Degradation> degraded) {
        String reason;
        try {
            VectorResult result = future.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
            if (result.primaryFailure() != null) {
                log.warn("knowledge search with backup vectors: {}", result.primaryFailure());
                degraded.add(new Degradation(Stage.VECTOR_PRIMARY, result.primaryFailure()));
            }
            return result.hits();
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
    private static List<Fused> window(KeywordSearch keywords, List<Fused> live, int size,
            Map<String, StoredChunk> chunks) {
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

    /** One reranked candidate: the chunk's own relevance, its document's, and what the order is by. */
    private record Scored(Fused fused, double chunkScore, Double documentScore, double combined) {
    }

    /**
     * Two-level rerank (T209, ADR-0019). The chunks are scored on "title / section + text"; in parallel the
     * documents they belong to are scored once each on "title + opening" (who the document is about). The order
     * is {@code chunk + documentWeight * document}: the document score picks the right one of two look-alike
     * contracts, the chunk score the right clause within it. Putting the opening into every chunk's input
     * instead made all chunks of a document look alike to the reranker. Without the document score (weight 0,
     * or its call failed) the order is the chunk score alone; without the chunk score the search is not
     * reranked.
     *
     * @return best first, or {@code null} when the chunk rerank failed
     */
    private List<Scored> rerank(String query, List<Fused> window, Map<String, StoredChunk> chunks,
            List<Degradation> degraded) {
        double weight = properties.rerank().documentWeight();
        List<String> docIds = new ArrayList<>();
        Map<String, String> docTexts = new LinkedHashMap<>();
        for (Fused f : window) {
            StoredChunk c = chunks.get(f.chunkId());
            docTexts.putIfAbsent(c.docId(), documentText(c));
        }
        docIds.addAll(docTexts.keySet());
        Future<RerankResult> documentSide = weight > 0 && docIds.size() > 1
                ? executor.submit(() -> model.rerank(new RerankRequest(query, List.copyOf(docTexts.values()),
                        docIds.size())))
                : null;
        List<String> texts = window.stream().map(f -> rerankText(chunks.get(f.chunkId()))).toList();
        RerankResult chunkSide;
        try {
            chunkSide = model.rerank(new RerankRequest(query, texts, texts.size()));
        } catch (ModelClientException e) {
            if (documentSide != null) {
                documentSide.cancel(true);
            }
            log.warn("knowledge search without rerank: {}", e.kind());
            degraded.add(new Degradation(Stage.RERANK, "MODEL_" + e.kind()));
            return null;
        }
        noteStandIn(chunkSide, Stage.RERANK_PRIMARY, degraded);
        Map<String, Double> documentScores = documentSide == null ? Map.of()
                : awaitDocumentScores(documentSide, docIds, degraded);
        List<Scored> scored = new ArrayList<>();
        for (RerankResult.Ranked r : chunkSide.results()) {
            Fused f = window.get(r.index());
            Double doc = documentScores.get(chunks.get(f.chunkId()).docId());
            scored.add(new Scored(f, r.score(), doc, doc == null ? r.score() : r.score() + weight * doc));
        }
        // Stable on ties: the reranker's own order, which follows the fused order on equal scores.
        scored.sort(Comparator.comparingDouble(Scored::combined).reversed());
        return scored;
    }

    private Map<String, Double> awaitDocumentScores(Future<RerankResult> future, List<String> docIds,
            List<Degradation> degraded) {
        try {
            RerankResult r = future.get(properties.vectorTimeout().toMillis(), TimeUnit.MILLISECONDS);
            Map<String, Double> scores = new HashMap<>();
            noteStandIn(r, Stage.DOCUMENT_RERANK, degraded);
            r.results().forEach(ranked -> scores.put(docIds.get(ranked.index()), ranked.score()));
            // A document the model left out of its answer gets no bonus rather than a guess.
            return scores;
        } catch (ExecutionException e) {
            String reason = e.getCause() instanceof ModelClientException m ? "MODEL_" + m.kind()
                    : e.getCause().getClass().getSimpleName();
            log.warn("knowledge search without document rerank: {}", reason);
            degraded.add(new Degradation(Stage.DOCUMENT_RERANK, reason));
        } catch (TimeoutException e) {
            future.cancel(true);
            log.warn("knowledge search without document rerank: TIMEOUT");
            degraded.add(new Degradation(Stage.DOCUMENT_RERANK, "TIMEOUT"));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            future.cancel(true);
            degraded.add(new Degradation(Stage.DOCUMENT_RERANK, "INTERRUPTED"));
        }
        return Map.of();
    }

    /**
     * The chunk and the document scores may come from different models. Only {@link Stage#RERANK_PRIMARY}, for the
     * chunk scores, switches off the refusal threshold; it also covers document scores by a stand-in.
     */
    private static void noteStandIn(RerankResult result, Stage stage, List<Degradation> degraded) {
        if (result.provider() != ModelProvider.QWEN
                && degraded.stream().noneMatch(d -> d.stage() == Stage.RERANK_PRIMARY)) {
            degraded.add(new Degradation(stage, "SCORED_BY_" + result.provider()));
        }
    }

    /** What the document-level rerank reads: the title and the document's opening (ADR-0019). */
    static String documentText(StoredChunk c) {
        String title = c.title() == null ? "" : c.title();
        return c.context() == null || c.context().isBlank() ? title : title + "\n" + c.context();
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

    private static SearchHit hit(int rank, Fused f, StoredChunk c, Double rerankScore, Double documentScore) {
        return new SearchHit(rank, c.chunkId(), c.docId(), c.version(), c.seq(), c.docType(), c.title(), c.section(),
                c.text(), c.startOffset(), c.endOffset(), c.contentHash(), f.score(), rerankScore, documentScore,
                f.vectorRank(), f.keywordRank());
    }
}
