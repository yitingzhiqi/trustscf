package io.github.yitingzhiqi.trustscf.ledger.outbox;

import io.github.yitingzhiqi.trustscf.common.core.error.BusinessException;
import io.github.yitingzhiqi.trustscf.common.core.error.CommonErrorCode;
import io.github.yitingzhiqi.trustscf.common.core.error.ErrorCode;
import io.github.yitingzhiqi.trustscf.ledger.LedgerErrorCode;
import io.github.yitingzhiqi.trustscf.ledger.api.AnchorRequest;
import io.github.yitingzhiqi.trustscf.ledger.api.StateChangeRequest;
import io.github.yitingzhiqi.trustscf.ledger.outbox.LedgerMessage.Status;
import java.time.Clock;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Accepts write requests: validate, store in the local message table, then (optionally) try the
 * chain once right away. The caller always gets an answer that does not depend on the chain being
 * up: the receipt when the chain answered, "accepted" when it did not.
 *
 * <p>Idempotency is by natural key, the same one the contract uses: (business key, hash) for an
 * anchor and (business key, request id) for a state change. A repeated request finds the stored
 * row and never creates a second message, so it never reaches the chain twice.
 */
public class LedgerCommandService {

    private final LedgerMessageRepository messages;
    private final LedgerMessageDispatcher dispatcher;
    private final TransactionTemplate transactions;
    private final Clock clock;
    private final boolean dispatchOnAccept;

    public LedgerCommandService(LedgerMessageRepository messages, LedgerMessageDispatcher dispatcher,
            TransactionTemplate transactions, Clock clock, boolean dispatchOnAccept) {
        this.messages = messages;
        this.dispatcher = dispatcher;
        this.transactions = transactions;
        this.clock = clock;
        this.dispatchOnAccept = dispatchOnAccept;
    }

    /** Result of a write request: the stored message and whether this call created it. */
    public record Accepted(LedgerMessage message, boolean duplicate) {
    }

    public Accepted anchor(AnchorRequest request) {
        return accept(LedgerMessage.dedupKey(request), () -> {
            messages.findLiveAnchorWithOtherHash(request).ifPresent(other -> {
                throw new BusinessException(LedgerErrorCode.HASH_CONFLICT);
            });
            return messages.insertAnchor(request, clock.instant());
        }, existing -> {
        });
    }

    public Accepted recordStateChange(StateChangeRequest request) {
        if (!request.from().canTransitionTo(request.to())) {
            // Never valid, so not worth a row or a transaction.
            throw new BusinessException(LedgerErrorCode.ILLEGAL_TRANSITION,
                    "Illegal transition " + request.from() + " -> " + request.to());
        }
        return accept(LedgerMessage.dedupKey(request), () -> messages.insertStateChange(request, clock.instant()),
                existing -> {
                    if (!existing.sameTransition(request)) {
                        throw new BusinessException(LedgerErrorCode.REQUEST_ID_CONFLICT);
                    }
                });
    }

    private Accepted accept(String dedupKey, Supplier<Long> insert,
            Consumer<LedgerMessage> checkDuplicate) {
        var existing = messages.findByDedupKey(dedupKey);
        if (existing.isPresent()) {
            return duplicate(existing.get(), checkDuplicate);
        }
        long id;
        try {
            // The checks and the insert commit together: either the message is stored or nothing is.
            id = transactions.execute(status -> insert.get());
        } catch (DuplicateKeyException race) {
            // A concurrent identical request inserted first; answer like any other duplicate.
            return duplicate(messages.findByDedupKey(dedupKey).orElseThrow(), checkDuplicate);
        }
        LedgerMessage stored = dispatchOnAccept
                ? dispatcher.dispatch(id).orElseGet(() -> messages.findById(id).orElseThrow())
                : messages.findById(id).orElseThrow();
        return new Accepted(rejectIfFailed(stored), false);
    }

    private static Accepted duplicate(LedgerMessage existing, Consumer<LedgerMessage> check) {
        check.accept(existing);
        return new Accepted(rejectIfFailed(existing), true);
    }

    /** A message the chain rejected answers every time with the same business error. */
    private static LedgerMessage rejectIfFailed(LedgerMessage message) {
        if (message.status() == Status.FAILED) {
            ErrorCode code = LedgerErrorCode.fromCode(message.lastErrorCode())
                    .<ErrorCode>map(c -> c)
                    .orElse(CommonErrorCode.CONFLICT);
            throw new BusinessException(code, code.defaultMessage() + " (message " + message.id() + ")");
        }
        return message;
    }

    /** Operator action: put a dead-lettered message back in the queue (idempotent for one already queued). */
    public LedgerMessage replay(long id) {
        LedgerMessage message = messages.findById(id)
                .orElseThrow(() -> new BusinessException(LedgerErrorCode.MESSAGE_NOT_FOUND));
        if (message.status() == Status.PENDING) {
            return message;
        }
        if (!messages.replay(id, clock.instant())) {
            throw new BusinessException(LedgerErrorCode.MESSAGE_NOT_REPLAYABLE,
                    "Message " + id + " is " + message.status() + "; only DEAD messages can be replayed");
        }
        return dispatchOnAccept
                ? dispatcher.dispatch(id).orElseGet(() -> messages.findById(id).orElseThrow())
                : messages.findById(id).orElseThrow();
    }

    public LedgerMessage find(long id) {
        return messages.findById(id).orElseThrow(() -> new BusinessException(LedgerErrorCode.MESSAGE_NOT_FOUND));
    }

    public List<LedgerMessage> findByStatus(Status status, int limit) {
        return messages.findByStatus(status, limit);
    }
}
