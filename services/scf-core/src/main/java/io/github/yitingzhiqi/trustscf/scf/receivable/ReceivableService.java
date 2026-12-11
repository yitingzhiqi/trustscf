package io.github.yitingzhiqi.trustscf.scf.receivable;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import io.github.yitingzhiqi.trustscf.common.core.error.BusinessException;
import io.github.yitingzhiqi.trustscf.ledger.api.ReceivableState;
import io.github.yitingzhiqi.trustscf.scf.ScfErrorCode;
import io.github.yitingzhiqi.trustscf.scf.command.CommandExecutor;
import io.github.yitingzhiqi.trustscf.scf.command.CommandLog;
import io.github.yitingzhiqi.trustscf.scf.event.BusinessEvents;
import io.github.yitingzhiqi.trustscf.scf.outbox.LedgerOutboxRepository;
import java.time.Clock;
import java.time.Instant;
import java.util.Optional;
import org.springframework.stereotype.Service;

/**
 * Receivable commands. Every state change, in one local transaction (opened by
 * {@link CommandExecutor}): check the transition, update the row under the optimistic lock, and
 * write the matching ledger outbox row and business event (T111). Neither the ledger nor Kafka is called
 * here (ADR-0006).
 */
@Service
public class ReceivableService {

    static final String CONFIRM = "RECEIVABLE_CONFIRM";
    static final String CANCEL = "RECEIVABLE_CANCEL";

    private final ReceivableMapper receivables;
    private final LedgerOutboxRepository outbox;
    private final CommandExecutor commands;
    private final BusinessEvents events;
    private final Clock clock;

    ReceivableService(ReceivableMapper receivables, LedgerOutboxRepository outbox, CommandExecutor commands,
            BusinessEvents events, Clock clock) {
        this.receivables = receivables;
        this.outbox = outbox;
        this.commands = commands;
        this.events = events;
        this.clock = clock;
    }

    /** The debtor confirms the debt (确权): CREATED → CONFIRMED. */
    public CommandExecutor.Result confirm(String requestId, long id) {
        return commands.execute(requestId, CONFIRM, id, CommandLog.fingerprint(CONFIRM, id),
                () -> transition(id, ReceivableStatus.CONFIRMED));
    }

    /** CREATED or CONFIRMED → CANCELLED. */
    public CommandExecutor.Result cancel(String requestId, long id) {
        return commands.execute(requestId, CANCEL, id, CommandLog.fingerprint(CANCEL, id),
                () -> transition(id, ReceivableStatus.CANCELLED));
    }

    public Receivable find(long id) {
        Receivable receivable = receivables.selectById(id);
        if (receivable == null) {
            throw new BusinessException(ScfErrorCode.RECEIVABLE_NOT_FOUND);
        }
        return receivable;
    }

    public Optional<Receivable> findByOrder(long orderId) {
        return Optional.ofNullable(receivables.selectOne(
                new LambdaQueryWrapper<Receivable>().eq(Receivable::getOrderId, orderId)));
    }

    /**
     * Inserts a new receivable in state CREATED with its outbox row (NONE → CREATED). Must run inside
     * the caller's command transaction.
     */
    public void create(Receivable receivable) {
        Instant now = clock.instant();
        receivable.setReceivableNo(Receivable.numberFor(receivable.getId()));
        receivable.setStatus(ReceivableStatus.CREATED);
        receivable.setVersion(0);
        receivable.setCreatedAt(now);
        receivable.setUpdatedAt(now);
        receivables.insert(receivable);
        outbox.insert(receivable.getReceivableNo(), ReceivableState.NONE, ReceivableState.CREATED, now);
        events.receivableChanged(receivable, null, now);
    }

    /**
     * Moves a receivable to {@code to}. Must run inside a command transaction; T106 reuses it for the
     * financing transitions.
     *
     * @throws BusinessException {@link ScfErrorCode#ILLEGAL_TRANSITION} when the state machine forbids
     *     it, {@link ScfErrorCode#CONCURRENT_UPDATE} when another transaction changed the row since it
     *     was read (the optimistic lock matched no row)
     */
    public void transition(long id, ReceivableStatus to) {
        Receivable receivable = find(id);
        ReceivableStatus from = receivable.getStatus();
        if (!from.canTransitionTo(to)) {
            throw new BusinessException(ScfErrorCode.ILLEGAL_TRANSITION,
                    "Receivable " + receivable.getReceivableNo() + " is " + from + " and cannot become " + to);
        }
        Instant now = clock.instant();
        receivable.setStatus(to);
        receivable.setUpdatedAt(now);
        // UPDATE receivable SET ..., version = version + 1 WHERE id = ? AND version = <read version>
        if (receivables.updateById(receivable) != 1) {
            throw new BusinessException(ScfErrorCode.CONCURRENT_UPDATE);
        }
        outbox.insert(receivable.getReceivableNo(), from.ledgerState(), to.ledgerState(), now);
        events.receivableChanged(receivable, from, now);
    }
}
