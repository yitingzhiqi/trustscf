package io.github.yitingzhiqi.trustscf.riskagent.audit;

import io.github.yitingzhiqi.trustscf.common.ai.ToolChatResult;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
class JdbcRunAuditStore implements RunAuditStore {

    private static final String SELECT_RUN = """
            SELECT run_id, kind, requested_by, question, question_sha256, status, attempts, started_at, finished_at,
                   outcome, answer, answer_sha256, provider, model, model_turns, input_tokens, output_tokens,
                   latency_ms, summary_sha256, anchor_status
            FROM ra_agent_run
            """;

    private final JdbcClient jdbc;
    private final JdbcTemplate batch;

    JdbcRunAuditStore(JdbcClient jdbc, JdbcTemplate batch) {
        this.jdbc = jdbc;
        this.batch = batch;
    }

    @Override
    public void start(AuditRun run, String requestId, Instant leaseUntil) {
        jdbc.sql("""
                INSERT INTO ra_agent_run (run_id, kind, requested_by, request_id, question, question_sha256,
                    status, lease_until, attempts, started_at)
                VALUES (:id, :kind, :by, :key, :question, :hash, 'RUNNING', :lease, 1, :started)
                """)
                .param("id", run.runId()).param("kind", run.kind().name()).param("by", run.requestedBy())
                .param("key", requestId).param("question", run.question()).param("hash", run.questionSha256())
                .param("lease", utc(leaseUntil)).param("started", utc(run.startedAt())).update();
    }

    @Override
    public Optional<AuditRun> findByRequest(String requestedBy, String requestId) {
        return jdbc.sql(SELECT_RUN + "WHERE requested_by = :by AND request_id = :key")
                .param("by", requestedBy).param("key", requestId).query(JdbcRunAuditStore::readRun)
                .optional().map(this::loadSteps);
    }

    @Override
    public Optional<AuditRun> findOwned(String runId, String requestedBy) {
        return jdbc.sql(SELECT_RUN + "WHERE run_id = :id AND requested_by = :by")
                .param("id", runId).param("by", requestedBy).query(JdbcRunAuditStore::readRun)
                .optional().map(this::loadSteps);
    }

    @Override
    public Optional<AuditRun> find(String runId) {
        return jdbc.sql(SELECT_RUN + "WHERE run_id = :id").param("id", runId).query(JdbcRunAuditStore::readRun)
                .optional().map(this::loadSteps);
    }

    @Override
    public List<String> runIdsAfter(String after, int limit) {
        return jdbc.sql("SELECT run_id FROM ra_agent_run WHERE run_id > :after ORDER BY run_id LIMIT :limit")
                .param("after", after).param("limit", limit).query(String.class).list();
    }

    @Override
    public List<String> missingProposalRuns() {
        return jdbc.sql("""
                SELECT DISTINCT p.run_id FROM ra_proposal p LEFT JOIN ra_agent_run r ON r.run_id = p.run_id
                WHERE r.run_id IS NULL ORDER BY p.run_id
                """).query(String.class).list();
    }

    @Override
    public boolean reclaim(AuditRun run, Instant now, Instant leaseUntil) {
        return jdbc.sql("""
                UPDATE ra_agent_run SET status = 'RUNNING', attempts = attempts + 1, started_at = :now,
                    lease_until = :lease, finished_at = NULL, failure_kind = NULL
                WHERE run_id = :id AND attempts = :attempt AND status = :previous
                    AND (status = 'FAILED' OR (status = 'RUNNING' AND lease_until < :now))
                """)
                .param("id", run.runId()).param("attempt", run.attempts()).param("previous", run.status().name())
                .param("now", utc(now)).param("lease", utc(leaseUntil)).update() == 1;
    }

    @Override
    @Transactional
    public boolean complete(AuditRun run) {
        AuditRun.Result result = run.result();
        int updated = jdbc.sql("""
                UPDATE ra_agent_run SET status = 'COMPLETED', outcome = :outcome, answer = :answer,
                    answer_sha256 = :answerHash, provider = :provider, model = :model, model_turns = :turns,
                    input_tokens = :input, output_tokens = :output, latency_ms = :latency, finished_at = :finished,
                    summary_sha256 = :summary, anchor_status = 'PENDING', anchor_next_at = :finished
                WHERE run_id = :id AND status = 'RUNNING' AND attempts = :attempt
                """)
                .param("id", run.runId()).param("attempt", run.attempts())
                .param("outcome", result.outcome().name()).param("answer", result.answer())
                .param("answerHash", result.answerSha256()).param("provider", result.provider())
                .param("model", result.model()).param("turns", result.modelTurns())
                .param("input", result.inputTokens()).param("output", result.outputTokens())
                .param("latency", result.latencyMs()).param("finished", utc(run.finishedAt()))
                .param("summary", run.summarySha256()).update();
        if (updated == 0) {
            return false;
        }
        if (!run.steps().isEmpty()) {
            batch.batchUpdate("""
                    INSERT INTO ra_tool_call (run_id, seq, turn, call_id, tool, arguments, arguments_truncated,
                        arguments_sha256, failed, result_sha256, result_chars, latency_ms, injection_signals)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """, run.steps().stream().map(s -> new Object[] {run.runId(), s.seq(), s.turn(), s.callId(),
                            s.tool(), s.arguments(), s.argumentsTruncated(), s.argumentsSha256(), s.failed(),
                            s.resultSha256(), s.resultChars(), s.latencyMs(), signalColumn(s.injectionSignals())})
                            .toList());
        }
        return true;
    }

    @Override
    public boolean fail(AuditRun run, String failureKind, Instant finishedAt) {
        return jdbc.sql("""
                UPDATE ra_agent_run SET status = 'FAILED', failure_kind = :kind, finished_at = :finished
                WHERE run_id = :id AND status = 'RUNNING' AND attempts = :attempt
                """)
                .param("id", run.runId()).param("attempt", run.attempts())
                .param("kind", failureKind).param("finished", utc(finishedAt)).update() == 1;
    }

    @Override
    public List<AnchorCandidate> dueAnchors(Instant now, int limit) {
        return jdbc.sql("""
                SELECT run_id, summary_sha256, anchor_attempts FROM ra_agent_run
                WHERE anchor_status = 'PENDING' AND anchor_next_at <= :now
                    AND (anchor_lease_until IS NULL OR anchor_lease_until <= :now)
                ORDER BY anchor_next_at, run_id LIMIT :limit
                """)
                .param("now", utc(now)).param("limit", limit)
                .query((rs, row) -> new AnchorCandidate(rs.getString("run_id"), rs.getString("summary_sha256"),
                        rs.getInt("anchor_attempts"))).list();
    }

    @Override
    public boolean claimAnchor(AnchorCandidate candidate, Instant now, Instant leaseUntil) {
        return jdbc.sql("""
                UPDATE ra_agent_run SET anchor_lease_until = :lease, anchor_attempts = anchor_attempts + 1
                WHERE run_id = :id AND anchor_status = 'PENDING' AND anchor_attempts = :attempts
                    AND anchor_next_at <= :now AND (anchor_lease_until IS NULL OR anchor_lease_until <= :now)
                """)
                .param("id", candidate.runId()).param("attempts", candidate.attempts())
                .param("now", utc(now)).param("lease", utc(leaseUntil)).update() == 1;
    }

    @Override
    public boolean finishAnchor(AnchorCandidate candidate, AuditRun.AnchorStatus status, Instant nextAt,
            String error) {
        return jdbc.sql("""
                UPDATE ra_agent_run SET anchor_status = :status, anchor_next_at = :nextAt,
                    anchor_lease_until = NULL, anchor_error = :error
                WHERE run_id = :id AND anchor_status = 'PENDING' AND anchor_attempts = :attempt
                """)
                .param("id", candidate.runId()).param("attempt", candidate.attempts() + 1)
                .param("status", status.name()).param("nextAt", nextAt == null ? null : utc(nextAt))
                .param("error", error).update() == 1;
    }

    private AuditRun loadSteps(AuditRun run) {
        if (run.status() != AuditRun.Status.COMPLETED) {
            return run;
        }
        List<AuditRun.Step> steps = jdbc.sql("""
                SELECT seq, turn, call_id, tool, arguments, arguments_truncated, arguments_sha256,
                    failed, result_sha256, result_chars, latency_ms, injection_signals
                FROM ra_tool_call WHERE run_id = :id ORDER BY seq
                """).param("id", run.runId()).query(JdbcRunAuditStore::readStep).list();
        return new AuditRun(run.runId(), run.kind(), run.requestedBy(), run.question(), run.questionSha256(),
                run.status(), run.attempts(), run.startedAt(), run.finishedAt(), run.result(), steps,
                run.summarySha256(), run.anchorStatus());
    }

    private static AuditRun readRun(ResultSet rs, int row) throws SQLException {
        String outcome = rs.getString("outcome");
        AuditRun.Result result = outcome == null ? null : new AuditRun.Result(ToolChatResult.Outcome.valueOf(outcome),
                rs.getString("answer"), rs.getString("answer_sha256"), rs.getString("provider"), rs.getString("model"),
                rs.getInt("model_turns"), rs.getInt("input_tokens"), rs.getInt("output_tokens"),
                rs.getLong("latency_ms"));
        String anchor = rs.getString("anchor_status");
        return new AuditRun(rs.getString("run_id"), AuditRun.Kind.valueOf(rs.getString("kind")),
                rs.getString("requested_by"), rs.getString("question"), rs.getString("question_sha256"),
                AuditRun.Status.valueOf(rs.getString("status")), rs.getInt("attempts"), instant(rs, "started_at"),
                instant(rs, "finished_at"), result, List.of(), rs.getString("summary_sha256"),
                anchor == null ? null : AuditRun.AnchorStatus.valueOf(anchor));
    }

    private static AuditRun.Step readStep(ResultSet rs, int row) throws SQLException {
        return new AuditRun.Step(rs.getInt("seq"), rs.getInt("turn"), rs.getString("call_id"), rs.getString("tool"),
                rs.getString("arguments"), rs.getBoolean("arguments_truncated"), rs.getString("arguments_sha256"),
                rs.getBoolean("failed"), rs.getString("result_sha256"), rs.getInt("result_chars"),
                rs.getLong("latency_ms"), signalList(rs.getString("injection_signals")));
    }

    /** Signal names joined by commas; NULL when there are none (rows written before V3 are NULL too). */
    static String signalColumn(List<String> signals) {
        return signals.isEmpty() ? null : String.join(",", signals);
    }

    static List<String> signalList(String column) {
        return column == null || column.isEmpty() ? List.of() : List.of(column.split(","));
    }

    private static LocalDateTime utc(Instant value) {
        return LocalDateTime.ofInstant(value, ZoneOffset.UTC);
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        LocalDateTime value = rs.getObject(column, LocalDateTime.class);
        return value == null ? null : value.toInstant(ZoneOffset.UTC);
    }
}
