package io.github.yitingzhiqi.trustscf.knowledge.index;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * The index columns of {@code kn_document_version} (V2). Every state change of an indexer is a conditional
 * update on {@code index_status = 'PENDING'} and on its lease token, so an indexer that lost its lease cannot
 * move a version that another indexer took over or finished.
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

    /**
     * The searchable version of each document (T205): the newest INDEXED one. Normally there is exactly one,
     * since publishing a version marks the older INDEXED one SUPERSEDED in the same transaction (ADR-0016).
     */
    public Map<String, Integer> indexedVersions(Collection<String> docIds) {
        if (docIds.isEmpty()) {
            return Map.of();
        }
        Map<String, Integer> versions = new HashMap<>();
        jdbc.sql("""
                SELECT doc_id, MAX(version) AS version FROM kn_document_version
                 WHERE index_status = 'INDEXED' AND doc_id IN (:docIds)
                 GROUP BY doc_id""")
                .param("docIds", List.copyOf(docIds))
                .query(rs -> {
                    versions.put(rs.getString("doc_id"), rs.getInt("version"));
                });
        return versions;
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

    /**
     * Takes the lease on a due PENDING version under a fresh {@code token}. Exactly one of several concurrent
     * callers gets true; every later change of this indexer passes the token and fails once someone else took over.
     */
    public boolean claim(long id, Instant now, Instant leaseUntil, String token) {
        return jdbc.sql("""
                UPDATE kn_document_version SET index_next_at = :leaseUntil, index_lease = :token
                 WHERE id = :id AND index_status = 'PENDING' AND index_next_at <= :now""")
                .param("id", id)
                .param("now", Timestamp.from(now))
                .param("leaseUntil", Timestamp.from(leaseUntil))
                .param("token", token)
                .update() == 1;
    }

    /** Extends the lease after each slice; false when this indexer no longer holds it. */
    public boolean renewLease(long id, String token, Instant leaseUntil) {
        return jdbc.sql("""
                UPDATE kn_document_version SET index_next_at = :leaseUntil
                 WHERE id = :id AND index_status = 'PENDING' AND index_lease = :token""")
                .param("id", id)
                .param("token", token)
                .param("leaseUntil", Timestamp.from(leaseUntil))
                .update() == 1;
    }

    /**
     * Locks every version row of the document until the surrounding transaction ends, so that publishing one
     * version and removing another never interleave. Must run inside a transaction.
     */
    public void lockDocument(String docId) {
        jdbc.sql("SELECT id FROM kn_document_version WHERE doc_id = :docId ORDER BY id FOR UPDATE")
                .param("docId", docId)
                .query(Long.class)
                .list();
    }

    /** True while this indexer still holds the lease of a PENDING version. */
    public boolean holdsLease(long id, String token) {
        return jdbc.sql("""
                SELECT COUNT(*) FROM kn_document_version
                 WHERE id = :id AND index_status = 'PENDING' AND index_lease = :token""")
                .param("id", id)
                .param("token", token)
                .query(Integer.class)
                .single() == 1;
    }

    /** True when a version newer than {@code version} is INDEXED: then this version must not be searchable. */
    public boolean hasNewerIndexed(String docId, int version) {
        return jdbc.sql("""
                SELECT COUNT(*) FROM kn_document_version
                 WHERE doc_id = :docId AND version > :version AND index_status = 'INDEXED'""")
                .param("docId", docId)
                .param("version", version)
                .query(Integer.class)
                .single() > 0;
    }

    public void markIndexed(long id, String token, int attempts, int chunks, Instant now) {
        jdbc.sql("""
                UPDATE kn_document_version
                   SET index_status = 'INDEXED', index_attempts = :attempts, index_error = NULL,
                       index_chunks = :chunks, indexed_at = :now, index_lease = NULL
                 WHERE id = :id AND index_status = 'PENDING' AND index_lease = :token""")
                .param("id", id)
                .param("token", token)
                .param("attempts", attempts)
                .param("chunks", chunks)
                .param("now", Timestamp.from(now))
                .update();
    }

    /** A newer version is INDEXED, so this one is not searchable. */
    public void markSuperseded(long id, String token, int attempts) {
        jdbc.sql("""
                UPDATE kn_document_version
                   SET index_status = 'SUPERSEDED', index_attempts = :attempts, index_lease = NULL
                 WHERE id = :id AND index_status = 'PENDING' AND index_lease = :token""")
                .param("id", id)
                .param("token", token)
                .param("attempts", attempts)
                .update();
    }

    /**
     * After {@code version} is INDEXED, older INDEXED versions are SUPERSEDED. Older PENDING versions stay
     * PENDING: when they run they find the newer INDEXED one, remove anything they wrote and supersede themselves.
     */
    public int supersedeOlderIndexed(String docId, int version) {
        return jdbc.sql("""
                UPDATE kn_document_version SET index_status = 'SUPERSEDED'
                 WHERE doc_id = :docId AND version < :version AND index_status = 'INDEXED'""")
                .param("docId", docId)
                .param("version", version)
                .update();
    }

    public void markFailed(long id, String token, int attempts, String errorCode) {
        jdbc.sql("""
                UPDATE kn_document_version
                   SET index_status = 'FAILED', index_attempts = :attempts, index_error = :error, index_lease = NULL
                 WHERE id = :id AND index_status = 'PENDING' AND index_lease = :token""")
                .param("id", id)
                .param("token", token)
                .param("attempts", attempts)
                .param("error", truncate(errorCode))
                .update();
    }

    public void markRetry(long id, String token, int attempts, Instant nextAt, String errorCode) {
        jdbc.sql("""
                UPDATE kn_document_version
                   SET index_attempts = :attempts, index_next_at = :nextAt, index_error = :error, index_lease = NULL
                 WHERE id = :id AND index_status = 'PENDING' AND index_lease = :token""")
                .param("id", id)
                .param("token", token)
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
