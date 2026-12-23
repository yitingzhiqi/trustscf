package io.github.yitingzhiqi.trustscf.knowledge.index;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** SQL access to {@code kn_index_generation} (V3, ADR-0041). */
@Repository
public class IndexGenerationRepository {

    private static final String SELECT = """
            SELECT id, status, rules_version, dimensions, max_chars, overlap_chars, lead_chars, vector_model,
                   backup_vector_model, vector_collection, keyword_index, created_by, created_at, activated_by, activated_at, dropped_by,
                   drop_requested_at, dropped_at
              FROM kn_index_generation
            """;

    private final JdbcClient jdbc;

    public IndexGenerationRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<IndexGeneration> findActive() {
        return jdbc.sql(SELECT + "WHERE status = 'ACTIVE'").query(IndexGenerationRepository::map).optional();
    }

    /** Every generation ever built, oldest first. */
    public List<IndexGeneration> findAll() {
        return jdbc.sql(SELECT + "ORDER BY id").query(IndexGenerationRepository::map).list();
    }

    /**
     * Every generation, locked until the surrounding transaction ends: rebuilds, switches and drops run one at a
     * time, and no version is published in any generation meanwhile (see {@link #lockWritable}).
     */
    public List<IndexGeneration> lockAll() {
        return jdbc.sql(SELECT + "ORDER BY id FOR UPDATE").query(IndexGenerationRepository::map).list();
    }

    /**
     * Holds off a switch or a drop until the surrounding transaction ends; false when the generation is no longer
     * written. Writing to the stores and publishing take it. Publishing takes it before the document's lock, so that a
     * switch sees either all of it or nothing.
     */
    public boolean lockWritable(int id) {
        return jdbc.sql("SELECT status FROM kn_index_generation WHERE id = :id FOR SHARE")
                .param("id", id)
                .query(String.class)
                .optional()
                .map(s -> GenerationStatus.valueOf(s).writable())
                .orElse(false);
    }

    /** Adds the first generation as ACTIVE; does nothing when another instance was faster. */
    public void insertFirst(IndexGeneration g) {
        insert("INSERT IGNORE", g);
    }

    public void insert(IndexGeneration g) {
        insert("INSERT", g);
    }

    private void insert(String verb, IndexGeneration g) {
        jdbc.sql(verb + """
                 INTO kn_index_generation (id, status, rules_version, dimensions, max_chars, overlap_chars, lead_chars,
                    vector_model, backup_vector_model, vector_collection, keyword_index, created_by, created_at, activated_by, activated_at)
                VALUES (:id, :status, :rules, :dimensions, :maxChars, :overlapChars, :leadChars,
                    :vectorModel, :backupVectorModel, :collection, :index,
                    :createdBy, :createdAt, :activatedBy, :activatedAt)""")
                .param("id", g.id())
                .param("status", g.status().name())
                .param("rules", g.spec().rulesVersion())
                .param("dimensions", g.spec().dimensions())
                .param("maxChars", g.spec().maxChars())
                .param("overlapChars", g.spec().overlapChars())
                .param("leadChars", g.spec().leadChars())
                .param("vectorModel", g.spec().vectorModel())
                .param("backupVectorModel", g.spec().backupVectorModel())
                .param("collection", g.vectorCollection())
                .param("index", g.keywordIndex())
                .param("createdBy", g.createdBy())
                .param("createdAt", Timestamp.from(g.createdAt()))
                .param("activatedBy", g.activatedBy())
                .param("activatedAt", timestamp(g.activatedAt()))
                .update();
    }

    /** Makes {@code id} the searched generation and the current one its standby. Must run under {@link #lockAll}. */
    public void activate(int id, String operator, Instant now) {
        // Two statements: the unique key allows one ACTIVE row at any moment, even inside the transaction.
        jdbc.sql("UPDATE kn_index_generation SET status = 'STANDBY' WHERE status = 'ACTIVE'").update();
        jdbc.sql("""
                UPDATE kn_index_generation SET status = 'ACTIVE', activated_by = :operator, activated_at = :now
                 WHERE id = :id""")
                .param("id", id)
                .param("operator", operator)
                .param("now", Timestamp.from(now))
                .update();
    }

    public void markDropping(int id, String operator, Instant now) {
        jdbc.sql("""
                UPDATE kn_index_generation
                   SET status = 'DROPPING', dropped_by = :operator, drop_requested_at = :now
                 WHERE id = :id""")
                .param("now", Timestamp.from(now))
                .param("id", id)
                .param("operator", operator)
                .update();
    }

    public void markDropped(int id, Instant now) {
        jdbc.sql("""
                UPDATE kn_index_generation SET status = 'DROPPED', dropped_at = :now
                 WHERE id = :id AND status = 'DROPPING'""")
                .param("id", id)
                .param("now", Timestamp.from(now))
                .update();
    }

    private static Timestamp timestamp(Instant instant) {
        return instant == null ? null : Timestamp.from(instant);
    }

    private static Instant instant(Timestamp timestamp) {
        return timestamp == null ? null : timestamp.toInstant();
    }

    private static IndexGeneration map(ResultSet rs, int row) throws SQLException {
        return new IndexGeneration(rs.getInt("id"), GenerationStatus.valueOf(rs.getString("status")),
                new IndexSpec(rs.getInt("rules_version"), rs.getInt("dimensions"), rs.getInt("max_chars"),
                        rs.getInt("overlap_chars"), rs.getInt("lead_chars"),
                        rs.getString("vector_model"), rs.getString("backup_vector_model")),
                rs.getString("vector_collection"), rs.getString("keyword_index"), rs.getString("created_by"),
                instant(rs.getTimestamp("created_at")), rs.getString("activated_by"),
                instant(rs.getTimestamp("activated_at")), rs.getString("dropped_by"),
                instant(rs.getTimestamp("drop_requested_at")),
                instant(rs.getTimestamp("dropped_at")));
    }
}
