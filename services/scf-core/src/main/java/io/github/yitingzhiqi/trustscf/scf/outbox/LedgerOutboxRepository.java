package io.github.yitingzhiqi.trustscf.scf.outbox;

import io.github.yitingzhiqi.trustscf.ledger.api.Digest;
import io.github.yitingzhiqi.trustscf.ledger.api.ReceivableState;
import io.github.yitingzhiqi.trustscf.scf.outbox.OutboxMessage.DeliveryType;
import io.github.yitingzhiqi.trustscf.scf.outbox.OutboxMessage.Status;
import java.nio.charset.StandardCharsets;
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
 * Table {@code ledger_outbox}. Every update that records an outcome is conditional on the lease
 * generation the worker claimed, so a worker that paused past its lease cannot overwrite the result
 * of the worker that took over.
 */
@Repository
public class LedgerOutboxRepository {

    private static final String COLUMNS = """
            id, business_key, delivery_type, from_state, to_state, anchor_hash, status, attempts, lease_generation, next_attempt_at,
            last_error_code, last_error, ledger_message_id, created_at""";

    /**
     * A state change waits while an earlier state change of the same key is PENDING: the ledger applies
     * state changes as compare-and-set in the order it receives them, so CONFIRMED must not overtake
     * CREATED. A row in flight stays PENDING, so it blocks its successors too. FAILED does not block
     * (it needs a person either way; ADR-0006).
     */
    private static final String NOT_BLOCKED = """
            (m.delivery_type = 'ANCHOR' OR NOT EXISTS (
                SELECT 1 FROM ledger_outbox p WHERE p.business_key = m.business_key AND p.id < m.id
                    AND p.delivery_type = 'STATE_CHANGE' AND p.status = 'PENDING'))""";

    private static final int MAX_ERROR_LENGTH = 500;

    private final JdbcClient jdbc;

    LedgerOutboxRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Inserts a PENDING row, due at once. Must run in the transaction of the state change it records. */
    public long insert(String businessKey, ReceivableState from, ReceivableState to, Instant now) {
        var keys = new GeneratedKeyHolder();
        jdbc.sql("""
                INSERT INTO ledger_outbox (business_key, from_state, to_state, status, next_attempt_at, created_at, updated_at)
                VALUES (:businessKey, :from, :to, 'PENDING', :now, :now, :now)""")
                .param("businessKey", businessKey)
                .param("from", from.name())
                .param("to", to.name())
                .param("now", ts(now))
                .update(keys, "id");
        return keys.getKeyAs(Number.class).longValue();
    }

    /** Retains the canonical event for verification and queues its SHA-256 in the business transaction. */
    public void insertAnchor(String businessKey, String canonicalEvent, Instant now) {
        var hash = Digest.sha256(canonicalEvent.getBytes(StandardCharsets.UTF_8));
        jdbc.sql("""
                INSERT INTO ledger_outbox
                    (business_key, delivery_type, anchor_hash, anchor_payload, status, next_attempt_at, created_at, updated_at)
                VALUES (:businessKey, 'ANCHOR', :hash, :payload, 'PENDING', :now, :now, :now)""")
                .param("businessKey", businessKey)
                .param("hash", hash.toHex())
                .param("payload", canonicalEvent)
                .param("now", ts(now))
                .update();
    }

    public Optional<OutboxMessage> findById(long id) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM ledger_outbox WHERE id = :id")
                .param("id", id)
                .query(LedgerOutboxRepository::map)
                .optional();
    }

    public List<OutboxMessage> findByBusinessKey(String businessKey) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM ledger_outbox WHERE business_key = :key ORDER BY id")
                .param("key", businessKey)
                .query(LedgerOutboxRepository::map)
                .list();
    }

    /** Due, unblocked PENDING rows, oldest due first. */
    public List<OutboxMessage> findDue(Instant now, int limit) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM ledger_outbox m"
                + " WHERE m.status = 'PENDING' AND m.next_attempt_at <= :now AND " + NOT_BLOCKED
                + " ORDER BY m.next_attempt_at, m.id LIMIT :limit")
                .param("now", ts(now))
                .param("limit", limit)
                .query(LedgerOutboxRepository::map)
                .list();
    }

    /**
     * Takes a lease: counts the attempt, bumps the generation and hides the row until
     * {@code leaseUntil}. If the process dies during the ledger call, the lease simply runs out and
     * the row is due again. False when another worker claimed it first.
     */
    public boolean claim(long id, long expectedGeneration, Instant now, Instant leaseUntil) {
        return jdbc.sql("""
                UPDATE ledger_outbox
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

    public boolean markDelivered(long id, long generation, long ledgerMessageId, Instant now) {
        return jdbc.sql("""
                UPDATE ledger_outbox
                   SET status = 'DELIVERED', ledger_message_id = :messageId,
                       last_error_code = NULL, last_error = NULL, updated_at = :now
                 WHERE id = :id AND status = 'PENDING' AND lease_generation = :generation""")
                .param("id", id)
                .param("generation", generation)
                .param("messageId", ledgerMessageId)
                .param("now", ts(now))
                .update() == 1;
    }

    public boolean markFailed(long id, long generation, String errorCode, String error, Instant now) {
        return jdbc.sql("""
                UPDATE ledger_outbox
                   SET status = 'FAILED', last_error_code = :errorCode, last_error = :error, updated_at = :now
                 WHERE id = :id AND status = 'PENDING' AND lease_generation = :generation""")
                .param("id", id)
                .param("generation", generation)
                .param("errorCode", errorCode)
                .param("error", truncate(error))
                .param("now", ts(now))
                .update() == 1;
    }

    /** Ends the lease early and makes the row due again at {@code nextAttemptAt}. */
    public boolean reschedule(long id, long generation, Instant nextAttemptAt, String errorCode, String error,
            Instant now) {
        return jdbc.sql("""
                UPDATE ledger_outbox
                   SET next_attempt_at = :next, last_error_code = :errorCode, last_error = :error, updated_at = :now
                 WHERE id = :id AND status = 'PENDING' AND lease_generation = :generation""")
                .param("id", id)
                .param("generation", generation)
                .param("next", ts(nextAttemptAt))
                .param("errorCode", errorCode)
                .param("error", truncate(error))
                .param("now", ts(now))
                .update() == 1;
    }

    /** Operator list: one page of rows in any of {@code statuses}, oldest first, ids above {@code afterId}. */
    public List<OutboxMessage> findByStatuses(Set<Status> statuses, long afterId, int limit) {
        return jdbc.sql("SELECT " + COLUMNS + """
                 FROM ledger_outbox
                WHERE status IN (:statuses) AND id > :afterId
                ORDER BY id LIMIT :limit""")
                .param("statuses", statuses.stream().map(Status::name).toList())
                .param("afterId", afterId)
                .param("limit", limit)
                .query(LedgerOutboxRepository::map)
                .list();
    }

    /**
     * Every row of one business key, oldest first, read and locked in the current transaction: until it
     * ends no worker can claim one of them and no new one can be inserted under the key.
     */
    public List<OutboxMessage> lockByBusinessKey(String businessKey) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM ledger_outbox WHERE business_key = :key ORDER BY id FOR UPDATE")
                .param("key", businessKey)
                .query(LedgerOutboxRepository::map)
                .list();
    }

    /**
     * Puts a FAILED row back in the queue, due at once, with a fresh backoff. The row keeps its id and
     * therefore its ledger request id; the lease generation moves on, so no older token stays valid.
     */
    public boolean replay(long id, Instant now) {
        return jdbc.sql("""
                UPDATE ledger_outbox
                   SET status = 'PENDING', attempts = 0, lease_generation = lease_generation + 1,
                       next_attempt_at = :now, updated_at = :now
                 WHERE id = :id AND status = 'FAILED'""")
                .param("id", id)
                .param("now", ts(now))
                .update() == 1;
    }

    /** Gives up a FAILED row for good; its last error stays on the row. */
    public boolean discard(long id, Instant now) {
        return jdbc.sql("""
                UPDATE ledger_outbox
                   SET status = 'DISCARDED', updated_at = :now
                 WHERE id = :id AND status = 'FAILED'""")
                .param("id", id)
                .param("now", ts(now))
                .update() == 1;
    }

    public long countByStatus(Status status) {
        return jdbc.sql("SELECT COUNT(*) FROM ledger_outbox WHERE status = :status")
                .param("status", status.name())
                .query(Long.class)
                .single();
    }

    private static OutboxMessage map(ResultSet rs, int row) throws SQLException {
        String hash = rs.getString("anchor_hash");
        return new OutboxMessage(
                rs.getLong("id"),
                rs.getString("business_key"),
                DeliveryType.valueOf(rs.getString("delivery_type")),
                state(rs.getString("from_state")),
                state(rs.getString("to_state")),
                hash == null ? null : Digest.ofHex(hash),
                Status.valueOf(rs.getString("status")),
                rs.getInt("attempts"),
                rs.getLong("lease_generation"),
                rs.getTimestamp("next_attempt_at").toInstant(),
                rs.getString("last_error_code"),
                rs.getString("last_error"),
                rs.getObject("ledger_message_id", Long.class),
                rs.getTimestamp("created_at").toInstant());
    }

    private static ReceivableState state(String value) {
        return value == null ? null : ReceivableState.valueOf(value);
    }

    private static Timestamp ts(Instant instant) {
        return Timestamp.from(instant);
    }

    private static String truncate(String text) {
        if (text == null || text.length() <= MAX_ERROR_LENGTH) {
            return text;
        }
        return text.substring(0, MAX_ERROR_LENGTH);
    }

    public record PendingBacklog(long count, Instant oldestCreatedAt) {
    }

    /** Counts all pending rows, including leased rows and rows waiting for retry. */
    public PendingBacklog pendingBacklog() {
        return jdbc.sql("""
                SELECT COUNT(*) AS pending_count, MIN(created_at) AS oldest_created_at
                  FROM ledger_outbox
                 WHERE status = 'PENDING'""")
                .query((rs, row) -> {
                    var oldest = rs.getTimestamp("oldest_created_at");
                    return new PendingBacklog(rs.getLong("pending_count"), oldest == null ? null : oldest.toInstant());
                })
                .single();
    }
}
