package io.github.yitingzhiqi.trustscf.ledger.outbox;

import io.github.yitingzhiqi.trustscf.ledger.api.AnchorRequest;
import io.github.yitingzhiqi.trustscf.ledger.api.ReceivableState;
import io.github.yitingzhiqi.trustscf.ledger.api.StateChangeRequest;
import io.github.yitingzhiqi.trustscf.ledger.outbox.LedgerMessage.Kind;
import io.github.yitingzhiqi.trustscf.ledger.outbox.LedgerMessage.Status;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Repository;

/**
 * SQL access to {@code ledger_message}. Every state change is a conditional {@code UPDATE ... WHERE
 * status = 'PENDING'}: whoever changes the row first wins, so several workers (or a worker and the
 * request thread) can never both record an outcome for the same attempt.
 */
@Repository
public class LedgerMessageRepository {

    private static final int MAX_ERROR_LENGTH = 500;
    private static final String COLUMNS = """
            id, kind, business_key, digest_hex, request_id, from_state, to_state, status, attempts,
            next_attempt_at, last_error_code, last_error, tx_hash, block_number, applied, created_at, updated_at,
            lease_generation""";

    private final JdbcClient jdbc;

    public LedgerMessageRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Inserts a PENDING anchor, due at {@code now}. Throws DuplicateKeyException on the same dedup key. */
    public long insertAnchor(AnchorRequest request, Instant now) {
        return insert(LedgerMessage.dedupKey(request), Kind.ANCHOR, request.businessKey().value(),
                request.hash().toHex(), null, null, null, now);
    }

    /** Inserts a PENDING state change, due at {@code now}. Throws DuplicateKeyException on the same dedup key. */
    public long insertStateChange(StateChangeRequest request, Instant now) {
        return insert(LedgerMessage.dedupKey(request), Kind.STATE_CHANGE, request.businessKey().value(), null,
                request.requestId().value(), request.from(), request.to(), now);
    }

    private long insert(String dedupKey, Kind kind, String businessKey, String digestHex, String requestId,
            ReceivableState from, ReceivableState to, Instant now) {
        var keys = new GeneratedKeyHolder();
        jdbc.sql("""
                INSERT INTO ledger_message (dedup_key, kind, business_key, digest_hex, request_id, from_state, to_state,
                    status, attempts, next_attempt_at, created_at, updated_at)
                VALUES (:dedupKey, :kind, :businessKey, :digestHex, :requestId, :fromState, :toState,
                    'PENDING', 0, :now, :now, :now)""")
                .param("dedupKey", dedupKey)
                .param("kind", kind.name())
                .param("businessKey", businessKey)
                .param("digestHex", digestHex)
                .param("requestId", requestId)
                .param("fromState", from == null ? null : from.name())
                .param("toState", to == null ? null : to.name())
                .param("now", ts(now))
                .update(keys, "id");
        return keys.getKeyAs(Number.class).longValue();
    }

    public Optional<LedgerMessage> findById(long id) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM ledger_message WHERE id = :id")
                .param("id", id)
                .query(LedgerMessageRepository::map)
                .optional();
    }

    public Optional<LedgerMessage> findByDedupKey(String dedupKey) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM ledger_message WHERE dedup_key = :dedupKey")
                .param("dedupKey", dedupKey)
                .query(LedgerMessageRepository::map)
                .optional();
    }

    /**
     * An anchor for the same key with another hash that has not been rejected. Used to refuse a
     * conflicting anchor at once instead of letting it fail later on chain.
     */
    public Optional<LedgerMessage> findLiveAnchorWithOtherHash(AnchorRequest request) {
        return jdbc.sql("SELECT " + COLUMNS + """
                 FROM ledger_message
                WHERE business_key = :businessKey AND kind = 'ANCHOR' AND digest_hex <> :digestHex
                  AND status NOT IN ('FAILED', 'DISCARDED')
                ORDER BY id LIMIT 1""")
                .param("businessKey", request.businessKey().value())
                .param("digestHex", request.hash().toHex())
                .query(LedgerMessageRepository::map)
                .optional();
    }

    /**
     * A state change waits while an earlier state change of the same business key is still PENDING or
     * DEAD: the chain applies them as compare-and-set, so sending a successor first would fail it for
     * good. FAILED, SUCCEEDED and DISCARDED predecessors do not block. Anchors are independent of each other.
     */
    private static final String NOT_BLOCKED = """
            (m.kind <> 'STATE_CHANGE' OR NOT EXISTS (
                SELECT 1 FROM ledger_message p
                 WHERE p.business_key = m.business_key AND p.kind = 'STATE_CHANGE' AND p.id < m.id
                   AND p.status IN ('PENDING', 'DEAD')))""";

    /** Ids of PENDING messages whose due time has come and that are not blocked, oldest due first. */
    public List<Long> findDueIds(Instant now, int limit) {
        return jdbc.sql("SELECT m.id FROM ledger_message m"
                + " WHERE m.status = 'PENDING' AND m.next_attempt_at <= :now AND " + NOT_BLOCKED
                + " ORDER BY m.next_attempt_at, m.id LIMIT :limit")
                .param("now", ts(now))
                .param("limit", limit)
                .query(Long.class)
                .list();
    }

    public List<LedgerMessage> findByStatus(Status status, int limit) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM ledger_message WHERE status = :status ORDER BY id LIMIT :limit")
                .param("status", status.name())
                .param("limit", limit)
                .query(LedgerMessageRepository::map)
                .list();
    }

    /** Operator list: one page of messages in any of {@code statuses}, oldest first, ids above {@code afterId}. */
    public List<LedgerMessage> findByStatuses(Set<Status> statuses, long afterId, int limit) {
        return jdbc.sql("SELECT " + COLUMNS + """
                 FROM ledger_message
                WHERE status IN (:statuses) AND id > :afterId
                ORDER BY id LIMIT :limit""")
                .param("statuses", statuses.stream().map(Status::name).toList())
                .param("afterId", afterId)
                .param("limit", limit)
                .query(LedgerMessageRepository::map)
                .list();
    }

    /**
     * Every message of {@code kind} under one business key, oldest first, read and locked in the current
     * transaction: until it ends no worker can claim one of them and no new one can be accepted under the key.
     */
    public List<LedgerMessage> lockByBusinessKey(String businessKey, Kind kind) {
        return jdbc.sql("SELECT " + COLUMNS + """
                 FROM ledger_message
                WHERE business_key = :businessKey AND kind = :kind
                ORDER BY id FOR UPDATE""")
                .param("businessKey", businessKey)
                .param("kind", kind.name())
                .query(LedgerMessageRepository::map)
                .list();
    }

    public long countByStatus(Status status) {
        return jdbc.sql("SELECT COUNT(*) FROM ledger_message WHERE status = :status")
                .param("status", status.name())
                .query(Long.class)
                .single();
    }

    /**
     * True when an earlier state change of the same key must reach the chain first (see
     * {@link #NOT_BLOCKED}). Safe to check before {@link #claim}: rows with a lower id already exist, and an
     * operator replay never turns one into a blocker while a later one is still to be sent
     * ({@link LedgerMessageOperations}), so the set of blockers can only shrink between the check and the claim.
     */
    public boolean isBlocked(long id) {
        return jdbc.sql("SELECT COUNT(*) FROM ledger_message m WHERE m.id = :id AND NOT " + NOT_BLOCKED)
                .param("id", id)
                .query(Integer.class)
                .single() > 0;
    }

    /**
     * Takes a lease on a due PENDING message: counts the attempt, bumps the lease generation and
     * hides the row until {@code leaseUntil}. A worker that dies mid-call simply lets the lease
     * expire and the message becomes due again. Returns false when another worker got it first or
     * it is not due.
     *
     * <p>{@code expectedGeneration} is the value the caller read before claiming; the claim succeeds
     * only if nobody claimed or replayed the row meanwhile, so {@code expectedGeneration + 1} is this
     * worker's own fencing token for every later update. The generation is never reset (unlike
     * {@code attempts}, which a replay resets), so a paused worker's token can never match a later lease.
     */
    public boolean claim(long id, long expectedGeneration, Instant now, Instant leaseUntil) {
        return jdbc.sql("""
                UPDATE ledger_message
                   SET attempts = attempts + 1, lease_generation = lease_generation + 1,
                       next_attempt_at = :leaseUntil, updated_at = :now
                 WHERE id = :id AND status = 'PENDING' AND next_attempt_at <= :now
                   AND lease_generation = :expectedGeneration""")
                .param("id", id)
                .param("expectedGeneration", expectedGeneration)
                .param("now", ts(now))
                .param("leaseUntil", ts(leaseUntil))
                .update() == 1;
    }

    public boolean markSucceeded(long id, long generation, String txHash, long blockNumber, boolean applied, Instant now) {
        return jdbc.sql("""
                UPDATE ledger_message
                   SET status = 'SUCCEEDED', tx_hash = :txHash, block_number = :blockNumber, applied = :applied,
                       last_error_code = NULL, last_error = NULL, updated_at = :now
                 WHERE id = :id AND status = 'PENDING' AND lease_generation = :generation""")
                .param("id", id)
                .param("generation", generation)
                .param("txHash", txHash)
                .param("blockNumber", blockNumber)
                .param("applied", applied)
                .param("now", ts(now))
                .update() == 1;
    }

    public boolean markFailed(long id, long generation, String errorCode, String error, Instant now) {
        return finish(id, generation, Status.FAILED, errorCode, error, now);
    }

    public boolean markDead(long id, long generation, String errorCode, String error, Instant now) {
        return finish(id, generation, Status.DEAD, errorCode, error, now);
    }

    private boolean finish(long id, long generation, Status status, String errorCode, String error, Instant now) {
        return jdbc.sql("""
                UPDATE ledger_message
                   SET status = :status, last_error_code = :errorCode, last_error = :error, updated_at = :now
                 WHERE id = :id AND status = 'PENDING' AND lease_generation = :generation""")
                .param("id", id)
                .param("generation", generation)
                .param("status", status.name())
                .param("errorCode", errorCode)
                .param("error", truncate(error))
                .param("now", ts(now))
                .update() == 1;
    }

    /** Schedules the next attempt after a transient failure. */
    public boolean scheduleRetry(long id, long generation, Instant nextAttemptAt, String errorCode, String error,
            Instant now) {
        return jdbc.sql("""
                UPDATE ledger_message
                   SET next_attempt_at = :nextAttemptAt, last_error_code = :errorCode, last_error = :error,
                       updated_at = :now
                 WHERE id = :id AND status = 'PENDING' AND lease_generation = :generation""")
                .param("id", id)
                .param("generation", generation)
                .param("nextAttemptAt", ts(nextAttemptAt))
                .param("errorCode", errorCode)
                .param("error", truncate(error))
                .param("now", ts(now))
                .update() == 1;
    }

    /**
     * Puts a DEAD or FAILED message back in the queue with a fresh attempt budget. Bumps the lease
     * generation so that no token handed out before the replay is valid afterwards. False in any other
     * status. Whether a FAILED message may be replayed is decided by {@link LedgerMessageOperations}.
     */
    public boolean replay(long id, Instant now) {
        return jdbc.sql("""
                UPDATE ledger_message
                   SET status = 'PENDING', attempts = 0, lease_generation = lease_generation + 1,
                       next_attempt_at = :now, updated_at = :now
                 WHERE id = :id AND status IN ('DEAD', 'FAILED')""")
                .param("id", id)
                .param("now", ts(now))
                .update() == 1;
    }

    /** Gives up a DEAD or FAILED message for good; its last error stays on the row. False in any other status. */
    public boolean discard(long id, Instant now) {
        return jdbc.sql("""
                UPDATE ledger_message
                   SET status = 'DISCARDED', updated_at = :now
                 WHERE id = :id AND status IN ('DEAD', 'FAILED')""")
                .param("id", id)
                .param("now", ts(now))
                .update() == 1;
    }

    private static String truncate(String value) {
        if (value == null || value.length() <= MAX_ERROR_LENGTH) {
            return value;
        }
        return value.substring(0, MAX_ERROR_LENGTH);
    }

    private static Timestamp ts(Instant instant) {
        return Timestamp.from(instant);
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp t = rs.getTimestamp(column);
        return t == null ? null : t.toInstant();
    }

    private static ReceivableState state(String value) {
        return value == null ? null : ReceivableState.valueOf(value);
    }

    private static LedgerMessage map(ResultSet rs, int row) throws SQLException {
        long block = rs.getLong("block_number");
        Long blockNumber = rs.wasNull() ? null : block;
        boolean appliedValue = rs.getBoolean("applied");
        Boolean applied = rs.wasNull() ? null : appliedValue;
        return new LedgerMessage(
                rs.getLong("id"),
                Kind.valueOf(rs.getString("kind")),
                rs.getString("business_key"),
                rs.getString("digest_hex"),
                rs.getString("request_id"),
                state(rs.getString("from_state")),
                state(rs.getString("to_state")),
                Status.valueOf(rs.getString("status")),
                rs.getInt("attempts"),
                instant(rs, "next_attempt_at"),
                rs.getString("last_error_code"),
                rs.getString("last_error"),
                rs.getString("tx_hash"),
                blockNumber,
                applied,
                instant(rs, "created_at"),
                instant(rs, "updated_at"),
                rs.getLong("lease_generation"));
    }

    public record PendingBacklog(long count, Instant oldestCreatedAt) {
    }

    /** Counts all pending rows, including leased rows and rows waiting for retry. */
    public PendingBacklog pendingBacklog() {
        return jdbc.sql("""
                SELECT COUNT(*) AS pending_count, MIN(created_at) AS oldest_created_at
                  FROM ledger_message
                 WHERE status = 'PENDING'""")
                .query((rs, row) -> {
                    var oldest = rs.getTimestamp("oldest_created_at");
                    return new PendingBacklog(rs.getLong("pending_count"), oldest == null ? null : oldest.toInstant());
                })
                .single();
    }
}
