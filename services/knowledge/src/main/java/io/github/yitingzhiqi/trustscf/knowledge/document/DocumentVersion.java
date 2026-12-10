package io.github.yitingzhiqi.trustscf.knowledge.document;

import java.time.Instant;

/**
 * One stored version of a document.
 *
 * @param contentHash SHA-256 of the original bytes, lower-case hex; what goes on chain
 * @param objectKey S3 key of the original, {@code documents/<docId>/<contentHash>}
 * @param anchorKey ledger business key, {@code DOC:<docId>:v<version>}
 * @param anchorError last ledger error code, null when none
 * @param ledgerMessageId the ledger's message id once SUBMITTED
 */
public record DocumentVersion(long id, String docId, int version, DocumentType type, String title, String mediaType,
        long sizeBytes, String contentHash, String objectKey, String anchorKey, AnchorStatus anchorStatus,
        int anchorAttempts, Instant anchorNextAt, String anchorError, Long ledgerMessageId, Instant createdAt,
        Instant submittedAt) {
}
