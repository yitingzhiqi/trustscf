package io.github.yitingzhiqi.trustscf.scf.command;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Table {@code command_log}: one row per applied request id. */
@Repository
public class CommandLog {

    /** A command already applied under a request id. */
    public record Entry(String requestId, String command, String fingerprint, long resultId) {
    }

    private final JdbcClient jdbc;

    CommandLog(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<Entry> find(String requestId) {
        return jdbc.sql("SELECT request_id, command, fingerprint, result_id FROM command_log WHERE request_id = :id")
                .param("id", requestId)
                .query((rs, n) -> new Entry(rs.getString(1), rs.getString(2), rs.getString(3), rs.getLong(4)))
                .optional();
    }

    /**
     * Claims the request id inside the caller's transaction. The primary key makes a concurrent
     * duplicate wait for this transaction, then fail with {@code DuplicateKeyException}.
     */
    public void insert(Entry entry, Instant now) {
        jdbc.sql("""
                INSERT INTO command_log (request_id, command, fingerprint, result_id, created_at)
                VALUES (:requestId, :command, :fingerprint, :resultId, :now)""")
                .param("requestId", entry.requestId())
                .param("command", entry.command())
                .param("fingerprint", entry.fingerprint())
                .param("resultId", entry.resultId())
                .param("now", java.sql.Timestamp.from(now))
                .update();
    }

    /** SHA-256 over the command name and its parameters, so a reused id with another payload is detected. */
    public static String fingerprint(String command, Object... parts) {
        var text = new StringBuilder(command);
        for (Object part : parts) {
            // A separator that cannot appear inside the values keeps ("a|b","c") apart from ("a","b|c").
            text.append('\u001f').append(part);
        }
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(text.toString().getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is mandatory in every JDK", e);
        }
    }
}
