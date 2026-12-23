package io.github.yitingzhiqi.trustscf.knowledge.index;

import java.time.Instant;

/**
 * Index state of one version.
 *
 * @param versionId row id in {@code kn_document_version}
 * @param error last failure code while PENDING or while vectors are missing, or why it FAILED; null when none
 * @param missingVectors the collection an INDEXED version still has to be added to because its model failed
 *                       (ADR-0047); null when nothing is missing
 * @param chunks number of chunks once INDEXED
 */
public record IndexState(long versionId, String docId, int version, IndexStatus status, int attempts,
        Instant nextAt, String error, Integer chunks, Instant indexedAt, VectorSide missingVectors) {
}
