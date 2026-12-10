package io.github.yitingzhiqi.trustscf.knowledge.index;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * The index columns of {@code kn_document_version} (V2). Every state change is a conditional update on
 * {@code index_status = 'PENDING'}, so a version that another indexer already finished is never moved back.
 */
@Repository
public class IndexRepository {

    private static final String COLUMNS = """
            id, doc_id, version, index_status, index_attempts, index_next_at, index_error, index_chunks, indexed_at""";

    private final JdbcClient jdbc;

    public IndexRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<IndexState> find(String docId, int version) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM kn_document_version WHERE doc_id = :docId AND version = :version")
                .param("docId", docId)
                .param("version", version)
                .query(IndexRepository::map)
                .optional();
    }

    public Optional<IndexState> findById(long id) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM kn_document_version WHERE id = :id")
                .param("id", id)
                .query(IndexRepository::map)
                .optional();
    }

    /** PENDING versions whose next attempt is due, oldest attempt time first. */
    public List<IndexState> findDue(Instant now, int limit) {
        return jdbc.sql("SELECT " + COLUMNS + """
                 FROM kn_document_version
                WHERE index_status = 'PENDING' AND index_next_at <= :now
                ORDER BY index_next_at, id
                LIMIT :limit""")
                .param("now", Timestamp.from(now))
                .param("limit", limit)
                .query(IndexRepository::map)
                .list();
    }

    /** Takes the lease on a due PENDING version. Exactly one of several concurrent callers gets true. */
    public boolean claim(long id, Instant now, Instant leaseUntil) {
        return jdbc.sql("""
                UPDATE kn_document_version SET index_next_at = :leaseUntil
                 WHERE id = :id AND index_status = 'PENDING' AND index_next_at <= :now""")
                .param("id", id)
                .param("now", Timestamp.from(now))
                .param("leaseUntil", Timestamp.from(leaseUntil))
                .update() == 1;
    }

    /** Extends a held lease after each slice; false when the version is no longer PENDING. */
    public boolean renewLease(long id, Instant leaseUntil) {
        return jdbc.sql("""
                UPDATE kn_document_version SET index_next_at = :leaseUntil
                 WHERE id = :id AND index_status = 'PENDING'""")
                .param("id", id)
                .param("leaseUntil", Timestamp.from(leaseUntil))
                .update() == 1;
    }

    /**
     * True when the document has a version newer than {@code version} that is or will be indexed (anything but
     * FAILED): then this version must not stay searchable.
     */
    public boolean hasNewerVersion(String docId, int version) {
        return jdbc.sql("""
                SELECT COUNT(*) FROM kn_document_version
                 WHERE doc_id = :docId AND version > :version AND index_status <> 'FAILED'""")
                .param("docId", docId)
                .param("version", version)
                .query(Integer.class)
                .single() > 0;
    }

    public void markIndexed(long id, int attempts, int chunks, Instant now) {
        jdbc.sql("""
                UPDATE kn_document_version
                   SET index_status = 'INDEXED', index_attempts = :attempts, index_error = NULL,
                       index_chunks = :chunks, indexed_at = :now
                 WHERE id = :id AND index_status = 'PENDING'""")
                .param("id", id)
                .param("attempts", attempts)
                .param("chunks", chunks)
                .param("now", Timestamp.from(now))
                .update();
    }

    /** This version is overtaken by a newer one; from PENDING (skipped) or INDEXED (chunks removed). */
    public void markSuperseded(long id, int attempts) {
        jdbc.sql("""
                UPDATE kn_document_version SET index_status = 'SUPERSEDED', index_attempts = :attempts
                 WHERE id = :id AND index_status IN ('PENDING', 'INDEXED')""")
                .param("id", id)
                .param("attempts", attempts)
                .update();
    }

    /** After {@code version} is indexed, every older INDEXED or PENDING version of the document is superseded. */
    public int supersedeOlder(String docId, int version) {
        return jdbc.sql("""
                UPDATE kn_document_version SET index_status = 'SUPERSEDED'
                 WHERE doc_id = :docId AND version < :version AND index_status IN ('PENDING', 'INDEXED')""")
                .param("docId", docId)
                .param("version", version)
                .update();
    }

    public void markFailed(long id, int attempts, String errorCode) {
        jdbc.sql("""
                UPDATE kn_document_version
                   SET index_status = 'FAILED', index_attempts = :attempts, index_error = :error
                 WHERE id = :id AND index_status = 'PENDING'""")
                .param("id", id)
                .param("attempts", attempts)
                .param("error", truncate(errorCode))
                .update();
    }

    public void markRetry(long id, int attempts, Instant nextAt, String errorCode) {
        jdbc.sql("""
                UPDATE kn_document_version
                   SET index_attempts = :attempts, index_next_at = :nextAt, index_error = :error
                 WHERE id = :id AND index_status = 'PENDING'""")
                .param("id", id)
                .param("attempts", attempts)
                .param("nextAt", Timestamp.from(nextAt))
                .param("error", truncate(errorCode))
                .update();
    }

    private static String truncate(String code) {
        return code == null || code.length() <= 64 ? code : code.substring(0, 64);
    }

    private static IndexState map(ResultSet rs, int row) throws SQLException {
        int chunks = rs.getInt("index_chunks");
        Integer boxedChunks = rs.wasNull() ? null : chunks;
        Timestamp indexedAt = rs.getTimestamp("indexed_at");
        return new IndexState(rs.getLong("id"), rs.getString("doc_id"), rs.getInt("version"),
                IndexStatus.valueOf(rs.getString("index_status")), rs.getInt("index_attempts"),
                rs.getTimestamp("index_next_at").toInstant(), rs.getString("index_error"), boxedChunks,
                indexedAt == null ? null : indexedAt.toInstant());
    }
}
