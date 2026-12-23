package io.github.yitingzhiqi.trustscf.knowledge.index;

import java.util.List;

/** Where and how the indexer writes one generation: its own chunker, vector size and stores. */
public record IndexTarget(int generationId, int dimensions, MarkdownChunker chunker, List<ChunkStore> stores) {

    public IndexTarget {
        stores = List.copyOf(stores);
    }
}
