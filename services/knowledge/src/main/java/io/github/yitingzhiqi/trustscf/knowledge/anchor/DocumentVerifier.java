package io.github.yitingzhiqi.trustscf.knowledge.anchor;

import io.github.yitingzhiqi.trustscf.common.core.error.BusinessException;
import io.github.yitingzhiqi.trustscf.knowledge.KnowledgeErrorCode;
import io.github.yitingzhiqi.trustscf.knowledge.document.DocumentIds;
import io.github.yitingzhiqi.trustscf.knowledge.document.DocumentVersion;
import io.github.yitingzhiqi.trustscf.knowledge.storage.ObjectStore;
import io.github.yitingzhiqi.trustscf.knowledge.storage.StorageUnavailableException;
import io.github.yitingzhiqi.trustscf.ledger.api.BusinessKey;
import io.github.yitingzhiqi.trustscf.ledger.api.Digest;
import io.github.yitingzhiqi.trustscf.ledger.api.LedgerUnavailableException;
import io.github.yitingzhiqi.trustscf.ledger.api.VerifyResult;
import java.util.Optional;
import org.springframework.stereotype.Service;

/**
 * Checks that a version's original is still what was anchored: reads the bytes back from S3, recomputes
 * SHA-256 and asks the ledger to compare it with the chain. The hash in the database is shown alongside but
 * never trusted for the verdict, because the database could be changed together with the object; for the
 * same reason the ledger key is derived from the document id and version number, not read from the row.
 * T206 calls this before quoting a document in an answer.
 */
@Service
public class DocumentVerifier {

    /** Verdict about one version. */
    public enum Status {
        /** The stored original hashes to exactly what is on chain. */
        MATCH,
        /** The stored original differs from what was anchored: it was changed after import. */
        MISMATCH,
        /** Nothing is on chain under the version's key yet (PENDING, or the ledger has not delivered it). */
        NOT_ANCHORED,
        /** The original is gone from the object store. */
        ORIGINAL_MISSING
    }

    /**
     * @param storedHash SHA-256 of the bytes now in S3, null when the object is missing
     * @param onChainHash the anchored hash, null when nothing is anchored or the original is missing
     */
    public record Verification(DocumentVersion version, Status status, String storedHash, String onChainHash) {
    }

    private final ObjectStore store;
    private final LedgerClient ledger;

    public DocumentVerifier(ObjectStore store, LedgerClient ledger) {
        this.store = store;
        this.ledger = ledger;
    }

    /**
     * A verdict together with the bytes it was computed from, so a caller that also needs the original (T206 checks
     * quoted passages against it) does not read the object twice and cannot see different bytes than were hashed.
     *
     * @param original the bytes now in S3, null when the object is missing
     */
    public record Checked(Verification verification, byte[] original) {
    }

    public Verification verify(DocumentVersion version) {
        return check(version).verification();
    }

    /** Like {@link #verify} but also returns the original that was hashed. */
    public Checked check(DocumentVersion version) {
        Optional<byte[]> original;
        try {
            original = store.get(version.objectKey());
        } catch (StorageUnavailableException e) {
            throw new BusinessException(KnowledgeErrorCode.STORAGE_UNAVAILABLE, e.getMessage(), e);
        }
        if (original.isEmpty()) {
            return new Checked(new Verification(version, Status.ORIGINAL_MISSING, null, null), null);
        }
        Digest stored = Digest.sha256(original.get());
        VerifyResult result;
        try {
            // The key comes from the requested document and version, never from the anchor_key column:
            // a row edited together with the object must not be able to point at another version's anchor.
            result = ledger.verify(BusinessKey.of(DocumentIds.anchorKey(version.docId(), version.version())), stored);
        } catch (LedgerUnavailableException e) {
            throw new BusinessException(KnowledgeErrorCode.LEDGER_UNAVAILABLE, e.getMessage(), e);
        }
        Status status = switch (result.status()) {
            case MATCH -> Status.MATCH;
            case MISMATCH -> Status.MISMATCH;
            case NOT_ANCHORED -> Status.NOT_ANCHORED;
        };
        return new Checked(new Verification(version, status, stored.toHex(),
                result.onChain().map(Digest::toHex).orElse(null)), original.get());
    }
}
