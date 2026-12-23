package io.github.yitingzhiqi.trustscf.riskagent.audit;

import io.github.yitingzhiqi.trustscf.riskagent.audit.AuditReport.Finding;
import io.github.yitingzhiqi.trustscf.riskagent.audit.AuditReport.Problem;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.IntStream;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/** {@link AuditReportStore} on MySQL tables {@code ra_audit_report} and {@code ra_audit_finding} (V4). */
@Repository
class JdbcAuditReportStore implements AuditReportStore {

    private static final String SELECT = """
            SELECT id, status, started_at, finished_at, runs, intact, not_finished, pending, unchecked,
                tampered, unreadable, missing, unanchored
            FROM ra_audit_report
            """;

    private final JdbcClient jdbc;
    private final JdbcTemplate batch;

    JdbcAuditReportStore(JdbcClient jdbc, JdbcTemplate batch) {
        this.jdbc = jdbc;
        this.batch = batch;
    }

    @Override
    @Transactional
    public long save(AuditReport report) {
        var keys = new GeneratedKeyHolder();
        jdbc.sql("""
                INSERT INTO ra_audit_report (status, started_at, finished_at, runs, intact, not_finished, pending,
                    unchecked, tampered, unreadable, missing, unanchored)
                VALUES (:status, :started, :finished, :runs, :intact, :notFinished, :pending, :unchecked,
                    :tampered, :unreadable, :missing, :unanchored)
                """)
                .param("status", report.status().name())
                .param("started", utc(report.startedAt())).param("finished", utc(report.finishedAt()))
                .param("runs", report.runs().total()).param("intact", report.runs().intact())
                .param("notFinished", report.runs().notFinished()).param("pending", report.runs().pending())
                .param("unchecked", report.runs().unchecked())
                .param("tampered", report.problems().get(Problem.TAMPERED))
                .param("unreadable", report.problems().get(Problem.UNREADABLE))
                .param("missing", report.problems().get(Problem.MISSING))
                .param("unanchored", report.problems().get(Problem.UNANCHORED))
                .update(keys, "id");
        long id = keys.getKeyAs(Number.class).longValue();
        List<Finding> findings = report.findings();
        if (!findings.isEmpty()) {
            batch.batchUpdate("""
                    INSERT INTO ra_audit_finding (report_id, seq, run_id, problem, stored_sha256,
                        recomputed_sha256, ledger_status)
                    VALUES (?, ?, ?, ?, ?, ?, ?)
                    """, IntStream.range(0, findings.size()).mapToObj(i -> {
                        Finding f = findings.get(i);
                        return new Object[] {id, i + 1, f.runId(), f.problem().name(), f.storedSha256(),
                                f.recomputedSha256(), f.ledgerStatus()};
                    }).toList());
        }
        return id;
    }

    @Override
    public List<AuditReport> list(long beforeId, int limit) {
        return jdbc.sql(SELECT + "WHERE id < :before ORDER BY id DESC LIMIT :limit")
                .param("before", beforeId).param("limit", limit)
                .query((rs, row) -> read(rs, List.of())).list();
    }

    @Override
    public Optional<AuditReport> find(long id) {
        List<Finding> findings = jdbc.sql("""
                SELECT run_id, problem, stored_sha256, recomputed_sha256, ledger_status
                FROM ra_audit_finding WHERE report_id = :id ORDER BY seq
                """).param("id", id)
                .query((rs, row) -> new Finding(rs.getString("run_id"), Problem.valueOf(rs.getString("problem")),
                        rs.getString("stored_sha256"), rs.getString("recomputed_sha256"),
                        rs.getString("ledger_status"))).list();
        return jdbc.sql(SELECT + "WHERE id = :id").param("id", id)
                .query((rs, row) -> read(rs, findings)).optional();
    }

    private static AuditReport read(ResultSet rs, List<Finding> findings) throws SQLException {
        return new AuditReport(rs.getLong("id"), AuditReport.Status.valueOf(rs.getString("status")),
                instant(rs, "started_at"), instant(rs, "finished_at"),
                new AuditReport.Tally(rs.getInt("runs"), rs.getInt("intact"), rs.getInt("not_finished"),
                        rs.getInt("pending"), rs.getInt("unchecked")),
                Map.of(Problem.TAMPERED, rs.getInt("tampered"), Problem.UNREADABLE, rs.getInt("unreadable"),
                        Problem.MISSING, rs.getInt("missing"), Problem.UNANCHORED, rs.getInt("unanchored")),
                findings);
    }

    private static LocalDateTime utc(Instant value) {
        return LocalDateTime.ofInstant(value, ZoneOffset.UTC);
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        return rs.getObject(column, LocalDateTime.class).toInstant(ZoneOffset.UTC);
    }
}
