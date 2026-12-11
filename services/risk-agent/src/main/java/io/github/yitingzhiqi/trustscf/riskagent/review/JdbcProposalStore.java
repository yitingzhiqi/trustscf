package io.github.yitingzhiqi.trustscf.riskagent.review;

import io.github.yitingzhiqi.trustscf.riskagent.review.RiskAdvice.Recommendation;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Repository;

/** {@link ProposalStore} on MySQL table {@code ra_proposal} (V1). */
@Repository
class JdbcProposalStore implements ProposalStore {

    private static final String COLUMNS = """
            id, requested_by, request_id, run_id, receivable_id, financing_id, financing_status, financing_amount,
            financing_updated_at, recommendation, advice_json, status, expires_at, decision, decided_by,
            decision_reason, scf_status, created_at, decided_at""";

    private final JdbcClient jdbc;

    JdbcProposalStore(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public Proposal insert(Proposal p) {
        var keys = new GeneratedKeyHolder();
        jdbc.sql("""
                INSERT INTO ra_proposal (requested_by, request_id, run_id, receivable_id, financing_id,
                    financing_status, financing_amount, financing_updated_at, recommendation, advice_json, status,
                    expires_at, created_at)
                VALUES (:requestedBy, :requestId, :runId, :receivableId, :financingId, :fStatus, :fAmount,
                    :fUpdatedAt, :recommendation, :advice, 'PENDING', :expiresAt, :createdAt)""")
                .param("requestedBy", p.requestedBy())
                .param("requestId", p.requestId())
                .param("runId", p.runId())
                .param("receivableId", p.receivableId())
                .param("financingId", p.financingId())
                .param("fStatus", p.snapshot().status())
                .param("fAmount", p.snapshot().amount())
                .param("fUpdatedAt", Timestamp.from(p.snapshot().updatedAt()))
                .param("recommendation", p.recommendation().name())
                .param("advice", p.adviceJson())
                .param("expiresAt", Timestamp.from(p.expiresAt()))
                .param("createdAt", Timestamp.from(p.createdAt()))
                .update(keys, "id");
        return find(keys.getKeyAs(Number.class).longValue()).orElseThrow();
    }

    @Override
    public Optional<Proposal> find(long id) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM ra_proposal WHERE id = :id").param("id", id)
                .query(JdbcProposalStore::map).optional();
    }

    @Override
    public Optional<Proposal> findByRequest(String requestedBy, String requestId) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM ra_proposal WHERE requested_by = :by AND request_id = :rid")
                .param("by", requestedBy).param("rid", requestId)
                .query(JdbcProposalStore::map).optional();
    }

    @Override
    public boolean claim(long id, Proposal.Decision decision, String decidedBy, String reason, Instant now) {
        return jdbc.sql("""
                UPDATE ra_proposal SET status = 'DECIDING', decision = :decision, decided_by = :by,
                    decision_reason = :reason, decided_at = :now
                WHERE id = :id AND status = 'PENDING' AND expires_at > :now""")
                .param("decision", decision.name()).param("by", decidedBy).param("reason", reason)
                .param("now", Timestamp.from(now)).param("id", id)
                .update() == 1;
    }

    @Override
    public boolean confirm(long id, String scfStatus, Instant now) {
        return jdbc.sql("""
                UPDATE ra_proposal SET status = 'CONFIRMED', scf_status = :scf, decided_at = :now
                WHERE id = :id AND status = 'DECIDING'""")
                .param("scf", scfStatus).param("now", Timestamp.from(now)).param("id", id)
                .update() == 1;
    }

    @Override
    public boolean release(long id) {
        return jdbc.sql("""
                UPDATE ra_proposal SET status = 'PENDING', decision = NULL, decided_by = NULL, decision_reason = NULL,
                    decided_at = NULL
                WHERE id = :id AND status = 'DECIDING'""")
                .param("id", id).update() == 1;
    }

    @Override
    public boolean markStale(long id, Proposal.Status from, Instant now) {
        return jdbc.sql("""
                UPDATE ra_proposal SET status = 'STALE', decided_at = :now
                WHERE id = :id AND status = :from""")
                .param("now", Timestamp.from(now)).param("id", id).param("from", from.name()).update() == 1;
    }

    @Override
    public boolean markExpired(long id) {
        return jdbc.sql("UPDATE ra_proposal SET status = 'EXPIRED' WHERE id = :id AND status = 'PENDING'")
                .param("id", id).update() == 1;
    }

    private static Proposal map(ResultSet rs, int row) throws SQLException {
        String decision = rs.getString("decision");
        return new Proposal(rs.getLong("id"), rs.getString("requested_by"), rs.getString("request_id"),
                rs.getString("run_id"), rs.getLong("receivable_id"), rs.getLong("financing_id"),
                new Proposal.Snapshot(rs.getString("financing_status"), rs.getBigDecimal("financing_amount"),
                        instant(rs, "financing_updated_at")),
                Recommendation.valueOf(rs.getString("recommendation")), rs.getString("advice_json"),
                Proposal.Status.valueOf(rs.getString("status")), instant(rs, "expires_at"),
                decision == null ? null : Proposal.Decision.valueOf(decision), rs.getString("decided_by"),
                rs.getString("decision_reason"), rs.getString("scf_status"), instant(rs, "created_at"),
                instant(rs, "decided_at"));
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp ts = rs.getTimestamp(column);
        return ts == null ? null : ts.toInstant();
    }
}
