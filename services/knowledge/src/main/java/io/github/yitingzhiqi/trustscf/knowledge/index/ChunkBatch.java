package io.github.yitingzhiqi.trustscf.knowledge.index;

import io.github.yitingzhiqi.trustscf.knowledge.document.DocumentVersion;
import java.util.List;

/**
 * Chunks of one version with their vectors, in the same order, ready for every {@link ChunkStore}.
 *
 * @param vectors one per chunk; the keyword store ignores them
 * @param lead the version's opening, stored with every chunk for keyword search and reranking (ADR-0019)
 */
public record ChunkBatch(DocumentVersion version, List<Chunk> chunks, List<float[]> vectors, DocumentLead lead) {

    public ChunkBatch {
        chunks = List.copyOf(chunks);
        vectors = List.copyOf(vectors);
        lead = lead == null ? DocumentLead.of("", null, 0) : lead;
        if (chunks.size() != vectors.size()) {
            throw new IllegalArgumentException("one vector per chunk expected");
        }
    }
}
