package io.github.yitingzhiqi.trustscf.knowledge.index;

import io.github.yitingzhiqi.trustscf.common.ai.EmbeddingModelId;
import java.util.ArrayList;
import java.util.List;

/**
 * Where and how the indexer writes one generation: its own chunker, vector size and stores.
 *
 * @param vectors one collection per embedding model, the primary first
 */
public record IndexTarget(int generationId, int dimensions, MarkdownChunker chunker, ChunkStore keywords,
        List<Vectors> vectors) {

    /** @param store holds vectors of {@code model} and of no other */
    public record Vectors(VectorSide side, EmbeddingModelId model, ChunkStore store) {
    }

    public IndexTarget {
        vectors = List.copyOf(vectors);
        if (vectors.isEmpty()) {
            throw new IllegalArgumentException("a generation has at least one vector collection");
        }
    }

    List<ChunkStore> stores() {
        List<ChunkStore> stores = new ArrayList<>();
        vectors.forEach(v -> stores.add(v.store()));
        stores.add(keywords);
        return stores;
    }
}
