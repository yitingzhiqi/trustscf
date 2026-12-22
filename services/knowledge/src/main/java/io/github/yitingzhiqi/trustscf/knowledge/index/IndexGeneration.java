package io.github.yitingzhiqi.trustscf.knowledge.index;

import java.time.Instant;

/**
 * One complete index over all documents: a Milvus collection and an Elasticsearch index built with one
 * {@link IndexSpec} (ADR-0041).
 *
 * @param id 1, 2, 3, ... in the order they were built
 * @param createdBy operator who started the rebuild, or {@code system} for the first generation
 */
public record IndexGeneration(int id, GenerationStatus status, IndexSpec spec, String vectorCollection,
        String keywordIndex, String createdBy, Instant createdAt, String activatedBy, Instant activatedAt,
        String droppedBy, Instant dropRequestedAt, Instant droppedAt) {
}
