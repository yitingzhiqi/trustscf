package io.github.yitingzhiqi.trustscf.scf.outbox;

import io.github.yitingzhiqi.trustscf.common.core.error.BusinessException;
import io.github.yitingzhiqi.trustscf.scf.ScfErrorCode;
import io.github.yitingzhiqi.trustscf.scf.outbox.OutboxMessage.DeliveryType;
import io.github.yitingzhiqi.trustscf.scf.outbox.OutboxMessage.Status;
import io.github.yitingzhiqi.trustscf.scf.outbox.OutboxOperationLog.Action;
import io.github.yitingzhiqi.trustscf.scf.outbox.OutboxOperationLog.OperatorAction;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionOperations;

/**
 * What an operator can do with outbox rows the ledger refused (T615, ADR-0039). Each action changes the row
 * and records who did it in one transaction that holds the locks of all rows of the same business key.
 *
 * <p>A replayed row keeps its id and so its ledger request id: the ledger answers it from its own table if it
 * already knows it. That also means the cause has to be fixed in the ledger first; until then the same
 * rejection comes back and the row is FAILED again.
 *
 * <p>Receivable states can come round again (a rejected financing returns the receivable to CONFIRMED), so an old
 * state change could pass the chain's compare-and-set at the wrong time. A FAILED state change is therefore
 * replayed only while no later one of the same key was delivered or is waiting.
 */
public class OutboxOperations {

    private static final Logger log = LoggerFactory.getLogger(OutboxOperations.class);

    /** Set by migration V3 on state changes that must never be sent. */
    private static final String LEGACY = "LEGACY_FINANCING_STATE_CHANGE";

    private static final Set<Status> OVERTAKING = Set.of(Status.PENDING, Status.DELIVERED);

    private final LedgerOutboxRepository outbox;
    private final OutboxOperationLog operations;
    private final TransactionOperations transactions;
    private final Clock clock;

    public OutboxOperations(LedgerOutboxRepository outbox, OutboxOperationLog operations,
            TransactionOperations transactions, Clock clock) {
        this.outbox = outbox;
        this.operations = operations;
        this.transactions = transactions;
        this.clock = clock;
    }

    /** A row with everything operators did to it, oldest action first. */
    public record Detail(OutboxMessage message, List<OperatorAction> actions) {
    }

    public List<OutboxMessage> list(Set<Status> statuses, long afterId, int limit) {
        return outbox.findByStatuses(statuses, afterId, limit);
    }

    public Detail find(long id) {
        return new Detail(load(id), operations.findByMessageId(id));
    }

    /**
     * Puts a FAILED row back in the queue; the background dispatcher sends it on its next run. A row already
     * in the queue is left alone, so repeating the call is harmless.
     */
    public Detail replay(long id, String operatorId) {
        OutboxMessage found = load(id);
        transactions.executeWithoutResult(status -> {
            List<OutboxMessage> sameKey = outbox.lockByBusinessKey(found.businessKey());
            OutboxMessage message = pick(sameKey, id);
            if (message.status() == Status.PENDING) {
                return;
            }
            whyNotReplayable(message, sameKey).ifPresent(why -> {
                throw new BusinessException(ScfErrorCode.OUTBOX_MESSAGE_NOT_REPLAYABLE,
                        "Outbox message " + id + " " + why);
            });
            Instant now = clock.instant();
            outbox.replay(id, now);
            record(message, Action.REPLAY, operatorId, null, now);
        });
        return find(id);
    }

    /** Gives up a FAILED row for good. A row already discarded is left alone. */
    public Detail discard(long id, String operatorId, String reason) {
        OutboxMessage found = load(id);
        transactions.executeWithoutResult(status -> {
            OutboxMessage message = pick(outbox.lockByBusinessKey(found.businessKey()), id);
            if (message.status() == Status.DISCARDED) {
                return;
            }
            Instant now = clock.instant();
            if (!outbox.discard(id, now)) {
                throw new BusinessException(ScfErrorCode.OUTBOX_MESSAGE_NOT_DISCARDABLE,
                        "Outbox message " + id + " is " + message.status() + "; only FAILED ones can be discarded");
            }
            record(message, Action.DISCARD, operatorId, reason, now);
        });
        return find(id);
    }

    private static Optional<String> whyNotReplayable(OutboxMessage message, List<OutboxMessage> sameKey) {
        if (message.status() != Status.FAILED) {
            return Optional.of("is " + message.status() + "; only FAILED ones can be replayed");
        }
        if (LEGACY.equals(message.lastErrorCode())) {
            return Optional.of("belongs to a retired format and must not reach the ledger");
        }
        if (message.deliveryType() == DeliveryType.ANCHOR) {
            return Optional.empty();
        }
        return sameKey.stream()
                .filter(m -> m.deliveryType() == DeliveryType.STATE_CHANGE && m.id() > message.id()
                        && OVERTAKING.contains(m.status()))
                .findFirst()
                .map(later -> "is out of date: later state change " + later.id() + " of the same key is "
                        + later.status());
    }

    private void record(OutboxMessage message, Action action, String operatorId, String reason, Instant now) {
        operations.insert(message.id(), new OperatorAction(action, operatorId, reason, message.status(),
                message.lastErrorCode(), now));
        log.info("Operator {} applied {} to outbox row {} ({} {}), was {} {}", operatorId, action, message.id(),
                message.deliveryType(), message.businessKey(), message.status(), message.lastErrorCode());
    }

    private OutboxMessage load(long id) {
        return outbox.findById(id)
                .orElseThrow(() -> new BusinessException(ScfErrorCode.OUTBOX_MESSAGE_NOT_FOUND));
    }

    private static OutboxMessage pick(List<OutboxMessage> sameKey, long id) {
        return sameKey.stream().filter(m -> m.id() == id).findFirst()
                .orElseThrow(() -> new BusinessException(ScfErrorCode.OUTBOX_MESSAGE_NOT_FOUND));
    }
}
