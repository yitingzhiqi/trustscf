package io.github.yitingzhiqi.trustscf.ledger.outbox;

import io.github.yitingzhiqi.trustscf.ledger.outbox.LedgerMessage.Status;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Table {@code ledger_message_operation}: the append-only record of operator actions (T615, ADR-0039). */
@Repository
public class MessageOperationLog {

    public enum Action { REPLAY, DISCARD }

    /** One operator action. {@code fromStatus} and {@code fromErrorCode} are the message as the operator found it. */
    public record OperatorAction(Action action, String operatorId, String reason, Status fromStatus, String fromErrorCode,
            Instant createdAt) {
    }

    private final JdbcClient jdbc;

    MessageOperationLog(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Must run in the transaction of the status change it records. */
    public void insert(long messageId, OperatorAction operation) {
        jdbc.sql("""
                INSERT INTO ledger_message_operation
                    (message_id, action, operator_id, reason, from_status, from_error_code, created_at)
                VALUES (:messageId, :action, :operatorId, :reason, :fromStatus, :fromErrorCode, :createdAt)""")
                .param("messageId", messageId)
                .param("action", operation.action().name())
                .param("operatorId", operation.operatorId())
                .param("reason", operation.reason())
                .param("fromStatus", operation.fromStatus().name())
                .param("fromErrorCode", operation.fromErrorCode())
                .param("createdAt", Timestamp.from(operation.createdAt()))
                .update();
    }

    /** Oldest first. */
    public List<OperatorAction> findByMessageId(long messageId) {
        return jdbc.sql("""
                SELECT action, operator_id, reason, from_status, from_error_code, created_at
                  FROM ledger_message_operation WHERE message_id = :messageId ORDER BY id""")
                .param("messageId", messageId)
                .query((rs, row) -> new OperatorAction(Action.valueOf(rs.getString("action")),
                        rs.getString("operator_id"), rs.getString("reason"),
                        Status.valueOf(rs.getString("from_status")), rs.getString("from_error_code"),
                        rs.getTimestamp("created_at").toInstant()))
                .list();
    }
}
