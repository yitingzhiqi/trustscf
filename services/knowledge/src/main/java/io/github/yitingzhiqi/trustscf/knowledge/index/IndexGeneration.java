package io.github.yitingzhiqi.trustscf.knowledge.index;

import java.time.Instant;

/**
 * One complete index over all documents: a Milvus collection per embedding model and an Elasticsearch index, built
 * with one {@link IndexSpec} (ADR-0041, ADR-0047).
 *
 * @param id 1, 2, 3, ... in the order they were built
 * @param createdBy operator who started the rebuild, or {@code system} for the first generation
 */
public record IndexGeneration(int id, GenerationStatus status, IndexSpec spec, String vectorCollection,
        String keywordIndex, String createdBy, Instant createdAt, String activatedBy, Instant activatedAt,
        String droppedBy, Instant dropRequestedAt, Instant droppedAt) {

    /** Where the vectors of the backup model are; null when the generation has none. */
    public String backupVectorCollection() {
        return spec.backupVectorModel() == null ? null : vectorCollection + "_backup";
    }
}
