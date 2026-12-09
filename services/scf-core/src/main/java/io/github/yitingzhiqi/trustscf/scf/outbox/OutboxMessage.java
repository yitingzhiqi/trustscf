package io.github.yitingzhiqi.trustscf.scf.outbox;

import io.github.yitingzhiqi.trustscf.ledger.api.BusinessKey;
import io.github.yitingzhiqi.trustscf.ledger.api.ReceivableState;
import io.github.yitingzhiqi.trustscf.ledger.api.RequestId;
import io.github.yitingzhiqi.trustscf.ledger.api.StateChangeRequest;
import java.time.Instant;

/** Row of {@code ledger_outbox}. */
public record OutboxMessage(
        long id,
        String businessKey,
        ReceivableState fromState,
        ReceivableState toState,
        Status status,
        int attempts,
        long leaseGeneration,
        Instant nextAttemptAt,
        String lastErrorCode,
        Long ledgerMessageId,
        Instant createdAt) {

    public enum Status {
        /** Waiting for delivery, or in flight under a lease. */
        PENDING,
        /** The ledger accepted it into its own message table; the ledger takes it to the chain. */
        DELIVERED,
        /** The ledger refused it for a business reason; never retried, needs a person. */
        FAILED
    }

    /** Prefix of the ledger request id, so ids from different callers never look alike on chain. */
    static final String REQUEST_ID_PREFIX = "scf-core-outbox-";

    /**
     * The ledger request id is derived from the row id (ADR-0002): every retry of this row sends the
     * same id, so the ledger and the contract apply it at most once.
     */
    public RequestId requestId() {
        return RequestId.of(REQUEST_ID_PREFIX + id);
    }

    public StateChangeRequest toRequest() {
        return new StateChangeRequest(BusinessKey.of(businessKey), requestId(), fromState, toState);
    }
}
