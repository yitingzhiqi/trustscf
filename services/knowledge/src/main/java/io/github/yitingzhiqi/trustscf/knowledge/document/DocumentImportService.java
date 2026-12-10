package io.github.yitingzhiqi.trustscf.knowledge.document;

import io.github.yitingzhiqi.trustscf.common.core.error.BusinessException;
import io.github.yitingzhiqi.trustscf.knowledge.KnowledgeErrorCode;
import io.github.yitingzhiqi.trustscf.knowledge.storage.ObjectStore;
import io.github.yitingzhiqi.trustscf.ledger.api.Digest;
import java.time.Clock;
import java.util.List;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

/**
 * Stores document versions (ADR-0015). Idempotent by content: importing bytes that a version of the same
 * document already holds returns that version with {@code created == false}, whatever the title says. New
 * content becomes the next version number. The original goes to S3 first, under a content-addressed key,
 * and only then is the row written, so a row never points at a missing object; a failure in between leaves
 * at most an unreferenced object that the next import of the same bytes reuses.
 */
@Service
public class DocumentImportService {

    /** A stored version and whether this call stored it. */
    public record Imported(DocumentVersion version, boolean created) {
    }

    /** Attempts at taking the next version number while other contents of the same document race for it. */
    static final int MAX_VERSION_ATTEMPTS = 5;

    private final DocumentRepository versions;
    private final ObjectStore store;
    private final Clock clock;

    public DocumentImportService(DocumentRepository versions, ObjectStore store, Clock clock) {
        this.versions = versions;
        this.store = store;
        this.clock = clock;
    }

    public Imported importVersion(ImportCommand command) {
        String hash = Digest.sha256(command.content()).toHex();
        var existing = versions.findByContent(command.docId(), hash);
        if (existing.isPresent()) {
            return new Imported(existing.get(), false);
        }
        store.put(DocumentIds.objectKey(command.docId(), hash), command.content(),
                command.mediaType() + ";charset=UTF-8");
        for (int attempt = 1; attempt <= MAX_VERSION_ATTEMPTS; attempt++) {
            int next = versions.latestVersion(command.docId()) + 1;
            try {
                long id = versions.insert(command.docId(), next, command.type(), command.title().strip(),
                        command.mediaType(), command.content().length, hash, clock.instant());
                return new Imported(versions.findById(id).orElseThrow(), true);
            } catch (DuplicateKeyException raced) {
                // Either the same content was stored concurrently (a replay), or another content took this
                // version number first (try the next one).
                var stored = versions.findByContent(command.docId(), hash);
                if (stored.isPresent()) {
                    return new Imported(stored.get(), false);
                }
            }
        }
        throw new BusinessException(KnowledgeErrorCode.VERSION_CONTENDED);
    }

    public List<DocumentVersion> versions(String docId) {
        var all = versions.findVersions(docId);
        if (all.isEmpty()) {
            throw new BusinessException(KnowledgeErrorCode.DOCUMENT_NOT_FOUND);
        }
        return all;
    }

    public DocumentVersion version(String docId, int version) {
        return versions.findVersion(docId, version)
                .orElseThrow(() -> new BusinessException(KnowledgeErrorCode.VERSION_NOT_FOUND));
    }

    /** The original bytes as stored in S3; empty array never returned, a missing object is an error here. */
    public byte[] content(DocumentVersion version) {
        return store.get(version.objectKey()).orElseThrow(() -> new BusinessException(
                KnowledgeErrorCode.VERSION_NOT_FOUND, "The original of this version is missing from the object store"));
    }
}
