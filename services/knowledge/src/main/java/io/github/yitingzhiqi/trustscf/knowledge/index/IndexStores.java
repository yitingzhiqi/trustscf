package io.github.yitingzhiqi.trustscf.knowledge.index;

import io.github.yitingzhiqi.trustscf.common.ai.EmbeddingModelId;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

/** The Milvus collections and Elasticsearch index of each generation, created once per process and reused. */
public class IndexStores {

    /** @param backup the collection of the backup embedding model; null when the generation has none (ADR-0047) */
    public record Stores(MilvusChunkStore milvus, MilvusChunkStore backup, ElasticsearchChunkStore elasticsearch) {
    }

    /** One vector collection and the only model whose vectors belong in it. */
    public record VectorStore(VectorSide side, EmbeddingModelId model, MilvusChunkStore store) {
    }

    private final Function<IndexGeneration, Stores> factory;
    private final ConcurrentHashMap<Integer, Stores> all = new ConcurrentHashMap<>();

    IndexStores(Function<IndexGeneration, Stores> factory) {
        this.factory = factory;
    }

    public Stores of(IndexGeneration generation) {
        return all.computeIfAbsent(generation.id(), id -> factory.apply(generation));
    }

    /** The vector collections of a generation with their models, the primary first. */
    public List<VectorStore> vectors(IndexGeneration generation) {
        Stores stores = of(generation);
        var primary = new VectorStore(VectorSide.PRIMARY, EmbeddingModelId.parse(generation.spec().vectorModel()),
                stores.milvus());
        return stores.backup() == null ? List.of(primary) : List.of(primary, new VectorStore(VectorSide.BACKUP,
                EmbeddingModelId.parse(generation.spec().backupVectorModel()), stores.backup()));
    }

    public IndexTarget target(IndexGeneration generation) {
        return new IndexTarget(generation.id(), generation.spec().dimensions(), generation.spec().chunker(),
                of(generation).elasticsearch(), vectors(generation).stream()
                        .map(v -> new IndexTarget.Vectors(v.side(), v.model(), v.store())).toList());
    }

    void forget(int generationId) {
        all.remove(generationId);
    }
}
