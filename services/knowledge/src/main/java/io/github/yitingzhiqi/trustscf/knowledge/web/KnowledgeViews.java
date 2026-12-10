package io.github.yitingzhiqi.trustscf.knowledge.web;

import io.github.yitingzhiqi.trustscf.knowledge.anchor.DocumentVerifier;
import io.github.yitingzhiqi.trustscf.knowledge.document.AnchorStatus;
import io.github.yitingzhiqi.trustscf.knowledge.document.DocumentType;
import io.github.yitingzhiqi.trustscf.knowledge.document.DocumentVersion;
import java.time.Instant;
import java.util.List;

/** JSON shapes of the knowledge API (services/knowledge/README.md). */
final class KnowledgeViews {

    private KnowledgeViews() {
    }

    /**
     * @param created only on import: true when this call stored the version, false for a replay
     */
    record VersionView(String docId, int version, DocumentType type, String title, String mediaType, long sizeBytes,
            String contentHash, String anchorKey, AnchorStatus anchorStatus, int anchorAttempts, String anchorError,
            Long ledgerMessageId, Instant createdAt, Instant submittedAt, Boolean created) {

        static VersionView of(DocumentVersion v, Boolean created) {
            return new VersionView(v.docId(), v.version(), v.type(), v.title(), v.mediaType(), v.sizeBytes(),
                    v.contentHash(), v.anchorKey(), v.anchorStatus(), v.anchorAttempts(), v.anchorError(),
                    v.ledgerMessageId(), v.createdAt(), v.submittedAt(), created);
        }
    }

    record DocumentView(String docId, int latestVersion, List<VersionView> versions) {

        static DocumentView of(String docId, List<DocumentVersion> versions) {
            return new DocumentView(docId, versions.getLast().version(),
                    versions.stream().map(v -> VersionView.of(v, null)).toList());
        }
    }

    /**
     * @param recordedHash the hash written at import time, for comparison only
     * @param storedHash the hash of the bytes in S3 now
     * @param onChainHash the anchored hash
     */
    record VerificationView(String docId, int version, String anchorKey, DocumentVerifier.Status status,
            String recordedHash, String storedHash, String onChainHash) {

        static VerificationView of(DocumentVerifier.Verification v) {
            return new VerificationView(v.version().docId(), v.version().version(), v.version().anchorKey(),
                    v.status(), v.version().contentHash(), v.storedHash(), v.onChainHash());
        }
    }
}
