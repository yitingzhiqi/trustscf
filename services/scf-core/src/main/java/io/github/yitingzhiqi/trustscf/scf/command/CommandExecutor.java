package io.github.yitingzhiqi.trustscf.scf.command;

import io.github.yitingzhiqi.trustscf.common.core.error.BusinessException;
import io.github.yitingzhiqi.trustscf.common.core.error.CommonErrorCode;
import io.github.yitingzhiqi.trustscf.scf.ScfErrorCode;
import java.time.Clock;
import java.util.regex.Pattern;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Runs a state-changing command at most once per request id (ADR-0006).
 *
 * <p>In one local transaction: claim the request id in {@code command_log}, then run the work (the
 * work updates rows under an optimistic lock and writes its outbox rows). Either all of it commits or
 * none of it does, so a failed attempt leaves the id free for a retry. Claiming first makes a
 * concurrent duplicate wait on the primary key until the first one commits or rolls back, so the
 * duplicate never runs the work at all. A retry of a committed
 * command gets the same answer without running again; the same id with another command or payload
 * is refused.
 */
@Component
public class CommandExecutor {

    /** Same rule as common-idempotency's {@code Idempotency-Key}: 1-128 visible ASCII characters. */
    private static final Pattern VALID_REQUEST_ID = Pattern.compile("[\\x21-\\x7E]{1,128}");

    /** Outcome: the id of the resource the command produced or changed, and whether this was a replay. */
    public record Result(long id, boolean replayed) {
    }

    private final CommandLog log;
    private final TransactionTemplate transactions;
    private final Clock clock;

    CommandExecutor(CommandLog log, TransactionTemplate transactions, Clock clock) {
        this.log = log;
        this.transactions = transactions;
        this.clock = clock;
    }

    /**
     * @param requestId the client's request id ({@code Idempotency-Key} header)
     * @param command stable command name, e.g. {@code RECEIVABLE_CONFIRM}
     * @param resultId id of the resource the command acts on; for a create, the pre-assigned new id
     * @param fingerprint {@link CommandLog#fingerprint} of the command and its parameters
     * @param work the state change; runs inside the same transaction, after the request id is claimed
     */
    public Result execute(String requestId, String command, long resultId, String fingerprint, Runnable work) {
        if (requestId == null || !VALID_REQUEST_ID.matcher(requestId).matches()) {
            throw new BusinessException(CommonErrorCode.IDEMPOTENCY_KEY_MISSING);
        }
        var known = log.find(requestId);
        if (known.isPresent()) {
            return replay(known.get(), command, fingerprint);
        }
        try {
            transactions.executeWithoutResult(status -> {
                log.insert(new CommandLog.Entry(requestId, command, fingerprint, resultId), clock.instant());
                work.run();
            });
            return new Result(resultId, false);
        } catch (RuntimeException failed) {
            // Everything rolled back. If a concurrent request with the same id committed meanwhile,
            // answer like any other replay; otherwise report this attempt's own failure.
            var winner = log.find(requestId);
            if (winner.isPresent()) {
                return replay(winner.get(), command, fingerprint);
            }
            if (failed instanceof DuplicateKeyException) {
                // Another unique key clashed (e.g. a second receipt for one order): a concurrent change won.
                throw new BusinessException(ScfErrorCode.CONCURRENT_UPDATE);
            }
            throw failed;
        }
    }

    private static Result replay(CommandLog.Entry entry, String command, String fingerprint) {
        if (!entry.command().equals(command) || !entry.fingerprint().equals(fingerprint)) {
            throw new BusinessException(ScfErrorCode.REQUEST_ID_CONFLICT);
        }
        return new Result(entry.resultId(), true);
    }
}
