package io.github.yitingzhiqi.trustscf.ledger.outbox;

import io.github.yitingzhiqi.trustscf.common.core.error.BusinessException;
import io.github.yitingzhiqi.trustscf.ledger.LedgerErrorCode;
import io.github.yitingzhiqi.trustscf.ledger.outbox.LedgerMessage.Kind;
import io.github.yitingzhiqi.trustscf.ledger.outbox.LedgerMessage.Status;
import io.github.yitingzhiqi.trustscf.ledger.outbox.MessageOperationLog.Action;
import io.github.yitingzhiqi.trustscf.ledger.outbox.MessageOperationLog.OperatorAction;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionOperations;

/**
 * What an operator can do with messages the ledger gave up on (T615, ADR-0039). Each action changes the
 * message and records who did it in one transaction that holds the locks of all messages of the same key.
 *
 * <p>Replay is safe to repeat because the message keeps its idempotency key: the contract applies it at most
 * once. What the contract cannot know is whether an old state change is still wanted. States can come round
 * again (a rejected financing returns a receivable to CONFIRMED), so a stale {@code CONFIRMED -> ...} could pass
 * the compare-and-set later on. A FAILED state change is therefore replayed only while no later one of the
 * same key has been sent or is waiting to be.
 */
public class LedgerMessageOperations {

    private static final Logger log = LoggerFactory.getLogger(LedgerMessageOperations.class);

    /** Later state changes in these states make an earlier FAILED one stale. */
    private static final Set<Status> OVERTAKING = Set.of(Status.PENDING, Status.DEAD, Status.SUCCEEDED);

    private final LedgerMessageRepository messages;
    private final MessageOperationLog operations;
    private final LedgerMessageDispatcher dispatcher;
    private final TransactionOperations transactions;
    private final Clock clock;
    private final boolean dispatchOnReplay;

    public LedgerMessageOperations(LedgerMessageRepository messages, MessageOperationLog operations,
            LedgerMessageDispatcher dispatcher, TransactionOperations transactions, Clock clock,
            boolean dispatchOnReplay) {
        this.messages = messages;
        this.operations = operations;
        this.dispatcher = dispatcher;
        this.transactions = transactions;
        this.clock = clock;
        this.dispatchOnReplay = dispatchOnReplay;
    }

    /** A message with everything operators did to it, oldest action first. */
    public record Detail(LedgerMessage message, List<OperatorAction> actions) {
    }

    public List<LedgerMessage> list(Set<Status> statuses, long afterId, int limit) {
        return messages.findByStatuses(statuses, afterId, limit);
    }

    public Detail find(long id) {
        return new Detail(load(id), operations.findByMessageId(id));
    }

    /**
     * Puts a DEAD message, or a FAILED one that can still succeed, back in the queue and tries it once.
     * A message already in the queue is left alone, so repeating the call is harmless.
     */
    public Detail replay(long id, String operatorId) {
        LedgerMessage found = load(id);
        boolean queued = Boolean.TRUE.equals(transactions.execute(status -> {
            List<LedgerMessage> sameKey = messages.lockByBusinessKey(found.businessKey(), found.kind());
            LedgerMessage message = pick(sameKey, id);
            if (message.status() == Status.PENDING) {
                return false;
            }
            whyNotReplayable(message, sameKey).ifPresent(why -> {
                throw new BusinessException(LedgerErrorCode.MESSAGE_NOT_REPLAYABLE, "Message " + id + " " + why);
            });
            Instant now = clock.instant();
            messages.replay(id, now);
            record(message, Action.REPLAY, operatorId, null, now);
            return true;
        }));
        if (queued && dispatchOnReplay) {
            dispatcher.dispatch(id);
        }
        return find(id);
    }

    /** Gives up a DEAD or FAILED message for good. A message already discarded is left alone. */
    public Detail discard(long id, String operatorId, String reason) {
        LedgerMessage found = load(id);
        transactions.executeWithoutResult(status -> {
            LedgerMessage message = pick(messages.lockByBusinessKey(found.businessKey(), found.kind()), id);
            if (message.status() == Status.DISCARDED) {
                return;
            }
            Instant now = clock.instant();
            if (!messages.discard(id, now)) {
                throw new BusinessException(LedgerErrorCode.MESSAGE_NOT_DISCARDABLE, "Message " + id + " is "
                        + message.status() + "; only FAILED and DEAD messages can be discarded");
            }
            record(message, Action.DISCARD, operatorId, reason, now);
        });
        return find(id);
    }

    private static Optional<String> whyNotReplayable(LedgerMessage message, List<LedgerMessage> sameKey) {
        if (message.status() == Status.DEAD) {
            return Optional.empty();
        }
        if (message.status() != Status.FAILED) {
            return Optional.of("is " + message.status() + "; only FAILED and DEAD messages can be replayed");
        }
        if (!LedgerErrorCode.STATE_MISMATCH.code().equals(message.lastErrorCode())) {
            // The contract's answer to the other rejections depends only on the message and on facts that never change.
            return Optional.of("was rejected with " + message.lastErrorCode() + ", which a replay cannot change");
        }
        return sameKey.stream()
                .filter(m -> m.kind() == Kind.STATE_CHANGE && m.id() > message.id()
                        && OVERTAKING.contains(m.status()))
                .findFirst()
                .map(later -> "is out of date: later state change " + later.id() + " of the same key is "
                        + later.status());
    }

    private void record(LedgerMessage message, Action action, String operatorId, String reason, Instant now) {
        operations.insert(message.id(), new OperatorAction(action, operatorId, reason, message.status(),
                message.lastErrorCode(), now));
        log.info("Operator {} applied {} to ledger message {} ({} {}), was {} {}", operatorId, action, message.id(),
                message.kind(), message.businessKey(), message.status(), message.lastErrorCode());
    }

    private LedgerMessage load(long id) {
        return messages.findById(id).orElseThrow(() -> new BusinessException(LedgerErrorCode.MESSAGE_NOT_FOUND));
    }

    private static LedgerMessage pick(List<LedgerMessage> sameKey, long id) {
        return sameKey.stream().filter(m -> m.id() == id).findFirst()
                .orElseThrow(() -> new BusinessException(LedgerErrorCode.MESSAGE_NOT_FOUND));
    }
}
