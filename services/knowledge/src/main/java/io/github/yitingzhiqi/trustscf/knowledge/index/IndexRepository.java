package io.github.yitingzhiqi.trustscf.knowledge.index;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Collection;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * {@code kn_index_state} (V3): one row per document version and index generation. Every state change of an indexer
 * is a conditional update on {@code status = 'PENDING'} and on its lease token, so an indexer that lost its lease
 * cannot move a version that another indexer took over or finished.
 */
@Repository
public class IndexRepository {

    /** A version without a state row has not been seen by the indexer yet: it is PENDING and due. */
    private static final String SELECT = """
            SELECT v.id, v.doc_id, v.version, COALESCE(s.status, 'PENDING') AS status,
                   COALESCE(s.attempts, 0) AS attempts, COALESCE(s.next_at, v.created_at) AS next_at, s.error,
                   s.chunks, s.indexed_at
              FROM kn_document_version v
              LEFT JOIN kn_index_state s ON s.version_id = v.id AND s.generation_id = :generation
            """;

    /** The row, while this indexer still holds its lease. */
    private static final String HELD = " WHERE generation_id = :generation AND version_id = :id AND status = 'PENDING'"
            + " AND lease = :token";

    private final JdbcClient jdbc;

    public IndexRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<IndexState> find(int generation, String docId, int version) {
        return jdbc.sql(SELECT + "WHERE v.doc_id = :docId AND v.version = :version")
                .param("generation", generation)
                .param("docId", docId)
                .param("version", version)
                .query(IndexRepository::map)
                .optional();
    }

    public Optional<IndexState> findById(int generation, long versionId) {
        return jdbc.sql(SELECT + "WHERE v.id = :id")
                .param("generation", generation)
                .param("id", versionId)
                .query(IndexRepository::map)
                .optional();
    }

    /**
     * The searchable version of each document in a generation (T205): the newest INDEXED one. Normally there is
     * exactly one, since publishing a version marks the older INDEXED one SUPERSEDED in the same transaction
     * (ADR-0016).
     */
    public Map<String, Integer> indexedVersions(int generation, Collection<String> docIds) {
        if (docIds.isEmpty()) {
            return Map.of();
        }
        Map<String, Integer> versions = new HashMap<>();
        jdbc.sql("""
                SELECT v.doc_id, MAX(v.version) AS version
                  FROM kn_document_version v
                  JOIN kn_index_state s ON s.version_id = v.id AND s.generation_id = :generation
                 WHERE s.status = 'INDEXED' AND v.doc_id IN (:docIds)
                 GROUP BY v.doc_id""")
                .param("generation", generation)
                .param("docIds", List.copyOf(docIds))
                .query(rs -> {
                    versions.put(rs.getString("doc_id"), rs.getInt("version"));
                });
        return versions;
    }

    /**
     * Adds a PENDING row, due now, for every version the generation has none for: new imports, and every document
     * when the generation is new. A duplicate means another instance added it at the same moment.
     */
    public int enqueueMissing(int generation, Instant now) {
        return jdbc.sql("""
                INSERT IGNORE INTO kn_index_state (generation_id, version_id, status, next_at)
                SELECT :generation, v.id, 'PENDING', :now
                  FROM kn_document_version v
                  LEFT JOIN kn_index_state s ON s.version_id = v.id AND s.generation_id = :generation
                 WHERE s.version_id IS NULL""")
                .param("generation", generation)
                .param("now", Timestamp.from(now))
                .update();
    }

    /**
     * PENDING versions whose next attempt is due, oldest attempt time first. Versions enqueued together come newest
     * first, so a rebuild indexes the latest version of a document and only marks the older ones SUPERSEDED,
     * without paying for their vectors.
     */
    public List<IndexState> findDue(int generation, Instant now, int limit) {
        return jdbc.sql(SELECT + """
                WHERE s.status = 'PENDING' AND s.next_at <= :now
                ORDER BY s.next_at, v.version DESC, v.id
                LIMIT :limit""")
                .param("generation", generation)
                .param("now", Timestamp.from(now))
                .param("limit", limit)
                .query(IndexRepository::map)
                .list();
    }

    /**
     * Takes the lease on a due PENDING version under a fresh {@code token}. Exactly one of several concurrent
     * callers gets true; every later change of this indexer passes the token and fails once someone else took over.
     * Refused once the generation is being dropped, so its stores can be deleted when the last lease is gone.
     */
    public boolean claim(int generation, long versionId, Instant now, Instant leaseUntil, String token) {
        return jdbc.sql("""
                UPDATE kn_index_state SET next_at = :leaseUntil, lease = :token
                 WHERE generation_id = :generation AND version_id = :id AND status = 'PENDING' AND next_at <= :now
                   AND EXISTS (SELECT 1 FROM kn_index_generation g
                                WHERE g.id = :generation AND g.status IN ('ACTIVE', 'STANDBY'))""")
                .param("generation", generation)
                .param("id", versionId)
                .param("now", Timestamp.from(now))
                .param("leaseUntil", Timestamp.from(leaseUntil))
                .param("token", token)
                .update() == 1;
    }

    /** Extends the lease after each slice; false when this indexer no longer holds it. */
    public boolean renewLease(int generation, long versionId, String token, Instant leaseUntil) {
        return jdbc.sql("UPDATE kn_index_state SET next_at = :leaseUntil" + HELD)
                .param("generation", generation)
                .param("id", versionId)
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

    /**
     * True while this indexer still holds the lease of a PENDING version. Locks the state row until the surrounding
     * transaction ends: an expired lease cannot be claimed by another indexer between this check and publishing.
     */
    public boolean holdsLease(int generation, long versionId, String token) {
        return jdbc.sql("SELECT version_id FROM kn_index_state" + HELD + " FOR UPDATE")
                .param("generation", generation)
                .param("id", versionId)
                .param("token", token)
                .query(Long.class)
                .optional()
                .isPresent();
    }

    /** True when a version newer than {@code version} is INDEXED: then this version must not be searchable. */
    public boolean hasNewerIndexed(int generation, String docId, int version) {
        return jdbc.sql("""
                SELECT COUNT(*) FROM kn_document_version v
                  JOIN kn_index_state s ON s.version_id = v.id AND s.generation_id = :generation
                 WHERE v.doc_id = :docId AND v.version > :version AND s.status = 'INDEXED'""")
                .param("generation", generation)
                .param("docId", docId)
                .param("version", version)
                .query(Integer.class)
                .single() > 0;
    }

    public void markIndexed(int generation, long versionId, String token, int attempts, int chunks, Instant now) {
        jdbc.sql("""
                UPDATE kn_index_state SET status = 'INDEXED', attempts = :attempts, error = NULL, chunks = :chunks,
                       indexed_at = :now, lease = NULL""" + HELD)
                .param("generation", generation)
                .param("id", versionId)
                .param("token", token)
                .param("attempts", attempts)
                .param("chunks", chunks)
                .param("now", Timestamp.from(now))
                .update();
    }

    /** A newer version is INDEXED, so this one is not searchable. */
    public void markSuperseded(int generation, long versionId, String token, int attempts) {
        jdbc.sql("UPDATE kn_index_state SET status = 'SUPERSEDED', attempts = :attempts, lease = NULL" + HELD)
                .param("generation", generation)
                .param("id", versionId)
                .param("token", token)
                .param("attempts", attempts)
                .update();
    }

    /**
     * After {@code version} is INDEXED, older INDEXED versions are SUPERSEDED. Older PENDING versions stay
     * PENDING: when they run they find the newer INDEXED one, remove anything they wrote and supersede themselves.
     */
    public int supersedeOlderIndexed(int generation, String docId, int version) {
        return jdbc.sql("""
                UPDATE kn_index_state s
                  JOIN kn_document_version v ON v.id = s.version_id
                   SET s.status = 'SUPERSEDED'
                 WHERE s.generation_id = :generation AND s.status = 'INDEXED'
                   AND v.doc_id = :docId AND v.version < :version""")
                .param("generation", generation)
                .param("docId", docId)
                .param("version", version)
                .update();
    }

    public void markFailed(int generation, long versionId, String token, int attempts, String errorCode) {
        jdbc.sql("""
                UPDATE kn_index_state SET status = 'FAILED', attempts = :attempts, error = :error, lease = NULL"""
                + HELD)
                .param("generation", generation)
                .param("id", versionId)
                .param("token", token)
                .param("attempts", attempts)
                .param("error", truncate(errorCode))
                .update();
    }

    public void markRetry(int generation, long versionId, String token, int attempts, Instant nextAt,
            String errorCode) {
        jdbc.sql("""
                UPDATE kn_index_state SET attempts = :attempts, next_at = :nextAt, error = :error, lease = NULL"""
                + HELD)
                .param("generation", generation)
                .param("id", versionId)
                .param("token", token)
                .param("attempts", attempts)
                .param("nextAt", Timestamp.from(nextAt))
                .param("error", truncate(errorCode))
                .update();
    }

    // ---- whole generations (T617, ADR-0041) ----------------------------------------------------------

    public boolean hasIndexed(int generation) {
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM kn_index_state WHERE generation_id = :generation"
                        + " AND status = 'INDEXED')")
                .param("generation", generation)
                .query(Integer.class)
                .single() == 1;
    }

    /** Versions per status; the ones without a state row yet count as PENDING. */
    public Map<IndexStatus, Integer> countByStatus(int generation) {
        Map<IndexStatus, Integer> counts = new EnumMap<>(IndexStatus.class);
        for (IndexStatus status : IndexStatus.values()) {
            counts.put(status, 0);
        }
        jdbc.sql("""
                SELECT COALESCE(s.status, 'PENDING') AS status, COUNT(*) AS versions
                  FROM kn_document_version v
                  LEFT JOIN kn_index_state s ON s.version_id = v.id AND s.generation_id = :generation
                 GROUP BY COALESCE(s.status, 'PENDING')""")
                .param("generation", generation)
                .query(rs -> {
                    counts.put(IndexStatus.valueOf(rs.getString("status")), rs.getInt("versions"));
                });
        return counts;
    }

    /**
     * Documents that {@code active} serves but {@code generation} does not, or only in an older version. A version
     * waiting in both (the model is down) is not listed: switching loses nothing.
     */
    public List<String> behind(int generation, int active) {
        return jdbc.sql("""
                SELECT a.doc_id
                  FROM (SELECT v.doc_id, MAX(v.version) AS version FROM kn_document_version v
                          JOIN kn_index_state s ON s.version_id = v.id
                         WHERE s.generation_id = :active AND s.status = 'INDEXED' GROUP BY v.doc_id) a
                  LEFT JOIN (SELECT v.doc_id, MAX(v.version) AS version FROM kn_document_version v
                          JOIN kn_index_state s ON s.version_id = v.id
                         WHERE s.generation_id = :generation AND s.status = 'INDEXED' GROUP BY v.doc_id) t
                    ON t.doc_id = a.doc_id
                 WHERE t.version IS NULL OR t.version < a.version
                 ORDER BY a.doc_id""")
                .param("active", active)
                .param("generation", generation)
                .query(String.class)
                .list();
    }

    /** Tries FAILED versions again, e.g. after the original was restored in S3. */
    public int requeueFailed(int generation, Instant now) {
        return jdbc.sql("""
                UPDATE kn_index_state SET status = 'PENDING', attempts = 0, next_at = :now
                 WHERE generation_id = :generation AND status = 'FAILED'""")
                .param("generation", generation)
                .param("now", Timestamp.from(now))
                .update();
    }

    public boolean hasLiveLease(int generation, Instant now) {
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM kn_index_state WHERE generation_id = :generation"
                        + " AND status = 'PENDING' AND lease IS NOT NULL AND next_at > :now)")
                .param("generation", generation)
                .param("now", Timestamp.from(now))
                .query(Integer.class)
                .single() == 1;
    }

    public void deleteGeneration(int generation) {
        jdbc.sql("DELETE FROM kn_index_state WHERE generation_id = :generation")
                .param("generation", generation)
                .update();
    }

    private static String truncate(String code) {
        return code == null || code.length() <= 64 ? code : code.substring(0, 64);
    }

    private static IndexState map(ResultSet rs, int row) throws SQLException {
        int chunks = rs.getInt("chunks");
        Integer boxedChunks = rs.wasNull() ? null : chunks;
        Timestamp indexedAt = rs.getTimestamp("indexed_at");
        return new IndexState(rs.getLong("id"), rs.getString("doc_id"), rs.getInt("version"),
                IndexStatus.valueOf(rs.getString("status")), rs.getInt("attempts"),
                rs.getTimestamp("next_at").toInstant(), rs.getString("error"), boxedChunks,
                indexedAt == null ? null : indexedAt.toInstant());
    }
}
