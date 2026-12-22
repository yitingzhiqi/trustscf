package io.github.yitingzhiqi.trustscf.scf.outbox;

import io.github.yitingzhiqi.trustscf.ledger.api.AnchorRequest;
import io.github.yitingzhiqi.trustscf.ledger.api.BusinessKey;
import io.github.yitingzhiqi.trustscf.ledger.api.Digest;
import io.github.yitingzhiqi.trustscf.ledger.api.ReceivableState;
import io.github.yitingzhiqi.trustscf.ledger.api.RequestId;
import io.github.yitingzhiqi.trustscf.ledger.api.StateChangeRequest;
import java.time.Instant;

/** Row of {@code ledger_outbox}. */
public record OutboxMessage(
        long id,
        String businessKey,
        DeliveryType deliveryType,
        ReceivableState fromState,
        ReceivableState toState,
        Digest anchorHash,
        Status status,
        int attempts,
        long leaseGeneration,
        Instant nextAttemptAt,
        String lastErrorCode,
        String lastError,
        Long ledgerMessageId,
        Instant createdAt) {

    public enum DeliveryType {
        STATE_CHANGE, ANCHOR
    }

    public enum Status {
        /** Waiting for delivery, or in flight under a lease. */
        PENDING,
        /** The ledger accepted it into its own message table; the ledger takes it to the chain. */
        DELIVERED,
        /** The ledger refused it for a business reason; never retried on its own, needs an operator. */
        FAILED,
        /** An operator gave it up (T615, ADR-0039). Final. */
        DISCARDED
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

    public AnchorRequest toAnchorRequest() {
        return new AnchorRequest(BusinessKey.of(businessKey), anchorHash);
    }
}
