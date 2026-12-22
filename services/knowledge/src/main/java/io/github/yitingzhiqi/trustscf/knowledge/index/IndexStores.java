package io.github.yitingzhiqi.trustscf.knowledge.index;

import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

/** The Milvus collection and Elasticsearch index of each generation, created once per process and reused. */
public class IndexStores {

    /** The two stores of one generation. */
    public record Pair(MilvusChunkStore milvus, ElasticsearchChunkStore elasticsearch) {
    }

    private final Function<IndexGeneration, Pair> factory;
    private final ConcurrentHashMap<Integer, Pair> pairs = new ConcurrentHashMap<>();

    IndexStores(Function<IndexGeneration, Pair> factory) {
        this.factory = factory;
    }

    public Pair of(IndexGeneration generation) {
        return pairs.computeIfAbsent(generation.id(), id -> factory.apply(generation));
    }

    IndexTarget target(IndexGeneration generation) {
        Pair pair = of(generation);
        return new IndexTarget(generation.id(), generation.spec().dimensions(), generation.spec().chunker(),
                List.of(pair.milvus(), pair.elasticsearch()));
    }

    void forget(int generationId) {
        pairs.remove(generationId);
    }
}
