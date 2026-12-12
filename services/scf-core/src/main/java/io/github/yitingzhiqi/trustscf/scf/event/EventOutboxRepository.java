package io.github.yitingzhiqi.trustscf.scf.event;

import io.github.yitingzhiqi.trustscf.scf.event.EventOutboxMessage.Status;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * Table {@code event_outbox}. Same lease-and-fence protocol as the ledger outbox (ADR-0006): every update
 * that records an outcome is conditional on the lease generation the worker claimed.
 */
@Repository
public class EventOutboxRepository {

    private static final String COLUMNS = """
            id, event_id, topic, message_key, payload, status, attempts, lease_generation, next_attempt_at,
            kafka_partition, kafka_offset""";

    /**
     * A row waits while an earlier row of the same topic and key is still PENDING: Kafka keeps the order of
     * one key only if we send in that order, so ORDER_SHIPPED never overtakes ORDER_PLACED, even when the
     * first send failed and is backing off.
     */
    private static final String NOT_BLOCKED = """
            NOT EXISTS (SELECT 1 FROM event_outbox p
                         WHERE p.topic = m.topic AND p.message_key = m.message_key AND p.id < m.id
                           AND p.status = 'PENDING')""";

    private static final int MAX_ERROR_LENGTH = 500;

    private final JdbcClient jdbc;

    EventOutboxRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Inserts a PENDING row, due at once. Must run in the transaction of the change it describes. */
    public void insert(String eventId, String topic, String messageKey, String payload, Instant now) {
        jdbc.sql("""
                INSERT INTO event_outbox (event_id, topic, message_key, payload, status, next_attempt_at, created_at, updated_at)
                VALUES (:eventId, :topic, :key, :payload, 'PENDING', :now, :now, :now)""")
                .param("eventId", eventId)
                .param("topic", topic)
                .param("key", messageKey)
                .param("payload", payload)
                .param("now", ts(now))
                .update();
    }

    /** Due, unblocked PENDING rows, oldest due first. */
    public List<EventOutboxMessage> findDue(Instant now, int limit) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM event_outbox m"
                + " WHERE m.status = 'PENDING' AND m.next_attempt_at <= :now AND " + NOT_BLOCKED
                + " ORDER BY m.next_attempt_at, m.id LIMIT :limit")
                .param("now", ts(now))
                .param("limit", limit)
                .query(EventOutboxRepository::map)
                .list();
    }

    public List<EventOutboxMessage> findByTopic(String topic) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM event_outbox WHERE topic = :topic ORDER BY id")
                .param("topic", topic)
                .query(EventOutboxRepository::map)
                .list();
    }

    /** Takes a lease; false when another worker claimed the row first. */
    public boolean claim(long id, long expectedGeneration, Instant now, Instant leaseUntil) {
        return jdbc.sql("""
                UPDATE event_outbox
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

    public boolean markPublished(long id, long generation, int partition, long offset, Instant now) {
        return jdbc.sql("""
                UPDATE event_outbox
                   SET status = 'PUBLISHED', kafka_partition = :partition, kafka_offset = :offset,
                       last_error = NULL, updated_at = :now
                 WHERE id = :id AND status = 'PENDING' AND lease_generation = :generation""")
                .param("id", id)
                .param("generation", generation)
                .param("partition", partition)
                .param("offset", offset)
                .param("now", ts(now))
                .update() == 1;
    }

    /** Ends the lease early and makes the row due again at {@code nextAttemptAt}. */
    public boolean reschedule(long id, long generation, Instant nextAttemptAt, String error, Instant now) {
        return jdbc.sql("""
                UPDATE event_outbox
                   SET next_attempt_at = :next, last_error = :error, updated_at = :now
                 WHERE id = :id AND status = 'PENDING' AND lease_generation = :generation""")
                .param("id", id)
                .param("generation", generation)
                .param("next", ts(nextAttemptAt))
                .param("error", truncate(error))
                .param("now", ts(now))
                .update() == 1;
    }

    public long countByStatus(Status status) {
        return jdbc.sql("SELECT COUNT(*) FROM event_outbox WHERE status = :status")
                .param("status", status.name())
                .query(Long.class)
                .single();
    }

    private static EventOutboxMessage map(ResultSet rs, int row) throws SQLException {
        return new EventOutboxMessage(
                rs.getLong("id"),
                rs.getString("event_id"),
                rs.getString("topic"),
                rs.getString("message_key"),
                rs.getString("payload"),
                Status.valueOf(rs.getString("status")),
                rs.getInt("attempts"),
                rs.getLong("lease_generation"),
                rs.getTimestamp("next_attempt_at").toInstant(),
                rs.getObject("kafka_partition", Integer.class),
                rs.getObject("kafka_offset", Long.class));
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
                  FROM event_outbox
                 WHERE status = 'PENDING'""")
                .query((rs, row) -> {
                    var oldest = rs.getTimestamp("oldest_created_at");
                    return new PendingBacklog(rs.getLong("pending_count"), oldest == null ? null : oldest.toInstant());
                })
                .single();
    }
}
