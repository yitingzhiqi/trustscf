package io.github.yitingzhiqi.trustscf.knowledge.document;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Repository;

/** SQL access to {@code kn_document_version}. Unique by (doc, version), (doc, content hash) and anchor key. */
@Repository
public class DocumentRepository {

    private static final String COLUMNS = """
            id, doc_id, version, doc_type, title, media_type, size_bytes, content_hash, object_key, anchor_key,
            anchor_status, anchor_attempts, anchor_next_at, anchor_error, ledger_message_id, created_at,
            submitted_at""";

    private static final RowMapper<DocumentVersion> MAPPER = DocumentRepository::map;

    private final JdbcClient jdbc;

    public DocumentRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Inserts a new PENDING version, due for anchoring at once. Throws DuplicateKeyException when the version
     * number or the content is already taken for this document.
     */
    public long insert(String docId, int version, DocumentType type, String title, String mediaType, long size,
            String contentHash, Instant now) {
        var keys = new GeneratedKeyHolder();
        jdbc.sql("""
                INSERT INTO kn_document_version (doc_id, version, doc_type, title, media_type, size_bytes,
                    content_hash, object_key, anchor_key, anchor_status, anchor_attempts, anchor_next_at, created_at)
                VALUES (:docId, :version, :type, :title, :mediaType, :size, :hash, :objectKey, :anchorKey,
                    'PENDING', 0, :now, :now)""")
                .param("docId", docId)
                .param("version", version)
                .param("type", type.name())
                .param("title", title)
                .param("mediaType", mediaType)
                .param("size", size)
                .param("hash", contentHash)
                .param("objectKey", DocumentIds.objectKey(docId, contentHash))
                .param("anchorKey", DocumentIds.anchorKey(docId, version))
                .param("now", Timestamp.from(now))
                .update(keys, "id");
        return keys.getKeyAs(Number.class).longValue();
    }

    /** Highest version number of the document, 0 when it has none. */
    public int latestVersion(String docId) {
        return jdbc.sql("SELECT COALESCE(MAX(version), 0) FROM kn_document_version WHERE doc_id = :docId")
                .param("docId", docId)
                .query(Integer.class)
                .single();
    }

    public Optional<DocumentVersion> findById(long id) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM kn_document_version WHERE id = :id")
                .param("id", id)
                .query(MAPPER)
                .optional();
    }

    public Optional<DocumentVersion> findVersion(String docId, int version) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM kn_document_version WHERE doc_id = :docId AND version = :version")
                .param("docId", docId)
                .param("version", version)
                .query(MAPPER)
                .optional();
    }

    public Optional<DocumentVersion> findByContent(String docId, String contentHash) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM kn_document_version WHERE doc_id = :docId AND content_hash = :hash")
                .param("docId", docId)
                .param("hash", contentHash)
                .query(MAPPER)
                .optional();
    }

    /** Every version of the document, oldest first. */
    public List<DocumentVersion> findVersions(String docId) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM kn_document_version WHERE doc_id = :docId ORDER BY version")
                .param("docId", docId)
                .query(MAPPER)
                .list();
    }

    /** PENDING versions whose next attempt is due, oldest attempt time first. */
    public List<DocumentVersion> findDueForAnchoring(Instant now, int limit) {
        return jdbc.sql("SELECT " + COLUMNS + """
                 FROM kn_document_version
                WHERE anchor_status = 'PENDING' AND anchor_next_at <= :now
                ORDER BY anchor_next_at, id
                LIMIT :limit""")
                .param("now", Timestamp.from(now))
                .param("limit", limit)
                .query(MAPPER)
                .list();
    }

    /**
     * Takes the lease on a due PENDING version by pushing its next attempt to {@code leaseUntil}. Exactly one
     * of several concurrent callers gets {@code true}.
     */
    public boolean claimForAnchoring(long id, Instant now, Instant leaseUntil) {
        return jdbc.sql("""
                UPDATE kn_document_version SET anchor_next_at = :leaseUntil
                 WHERE id = :id AND anchor_status = 'PENDING' AND anchor_next_at <= :now""")
                .param("id", id)
                .param("now", Timestamp.from(now))
                .param("leaseUntil", Timestamp.from(leaseUntil))
                .update() == 1;
    }

    public void markSubmitted(long id, int attempts, long ledgerMessageId, Instant now) {
        jdbc.sql("""
                UPDATE kn_document_version
                   SET anchor_status = 'SUBMITTED', anchor_attempts = :attempts, anchor_error = NULL,
                       ledger_message_id = :messageId, submitted_at = :now
                 WHERE id = :id AND anchor_status = 'PENDING'""")
                .param("id", id)
                .param("attempts", attempts)
                .param("messageId", ledgerMessageId)
                .param("now", Timestamp.from(now))
                .update();
    }

    public void markRejected(long id, int attempts, String errorCode) {
        jdbc.sql("""
                UPDATE kn_document_version
                   SET anchor_status = 'REJECTED', anchor_attempts = :attempts, anchor_error = :error
                 WHERE id = :id AND anchor_status = 'PENDING'""")
                .param("id", id)
                .param("attempts", attempts)
                .param("error", truncate(errorCode))
                .update();
    }

    public void markRetry(long id, int attempts, Instant nextAt, String errorCode) {
        jdbc.sql("""
                UPDATE kn_document_version
                   SET anchor_attempts = :attempts, anchor_next_at = :nextAt, anchor_error = :error
                 WHERE id = :id AND anchor_status = 'PENDING'""")
                .param("id", id)
                .param("attempts", attempts)
                .param("nextAt", Timestamp.from(nextAt))
                .param("error", truncate(errorCode))
                .update();
    }

    private static String truncate(String code) {
        return code == null || code.length() <= 64 ? code : code.substring(0, 64);
    }

    private static DocumentVersion map(ResultSet rs, int row) throws SQLException {
        long messageId = rs.getLong("ledger_message_id");
        Long boxedMessageId = rs.wasNull() ? null : messageId;
        Timestamp submittedAt = rs.getTimestamp("submitted_at");
        return new DocumentVersion(rs.getLong("id"), rs.getString("doc_id"), rs.getInt("version"),
                DocumentType.valueOf(rs.getString("doc_type")), rs.getString("title"), rs.getString("media_type"),
                rs.getLong("size_bytes"), rs.getString("content_hash"), rs.getString("object_key"),
                rs.getString("anchor_key"), AnchorStatus.valueOf(rs.getString("anchor_status")),
                rs.getInt("anchor_attempts"), rs.getTimestamp("anchor_next_at").toInstant(),
                rs.getString("anchor_error"), boxedMessageId, rs.getTimestamp("created_at").toInstant(),
                submittedAt == null ? null : submittedAt.toInstant());
    }
}
