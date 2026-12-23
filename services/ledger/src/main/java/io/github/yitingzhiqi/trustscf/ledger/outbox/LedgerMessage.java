package io.github.yitingzhiqi.trustscf.ledger.outbox;

import io.github.yitingzhiqi.trustscf.ledger.api.AnchorRequest;
import io.github.yitingzhiqi.trustscf.ledger.api.BusinessKey;
import io.github.yitingzhiqi.trustscf.ledger.api.Digest;
import io.github.yitingzhiqi.trustscf.ledger.api.ReceivableState;
import io.github.yitingzhiqi.trustscf.ledger.api.RequestId;
import io.github.yitingzhiqi.trustscf.ledger.api.StateChangeRequest;
import java.time.Instant;
import java.util.Objects;

/** One row of {@code ledger_message}: a write request and where it stands. */
public record LedgerMessage(
        long id,
        Kind kind,
        String businessKey,
        String digestHex,
        String requestId,
        ReceivableState fromState,
        ReceivableState toState,
        Status status,
        int attempts,
        Instant nextAttemptAt,
        String lastErrorCode,
        String lastError,
        String txHash,
        Long blockNumber,
        Boolean applied,
        Instant createdAt,
        Instant updatedAt,
        long leaseGeneration) {

    public enum Kind { ANCHOR, STATE_CHANGE }

    public enum Status {
        /** Waiting for its next attempt, or held by a worker until {@code nextAttemptAt}. */
        PENDING,
        /** On chain. {@code applied == false} means the chain already held this fact (idempotent replay). */
        SUCCEEDED,
        /** Rejected by the chain's rules (hash conflict, state mismatch, ...). Never retried on its own. */
        FAILED,
        /** Gave up after the last attempt. Stays so until an operator replays or discards it. */
        DEAD,
        /** An operator gave it up (T615, ADR-0039). Final; no longer holds back later state changes. */
        DISCARDED
    }

    /** A message that has never been claimed or replayed (lease generation 0). */
    public LedgerMessage(long id, Kind kind, String businessKey, String digestHex, String requestId,
            ReceivableState fromState, ReceivableState toState, Status status, int attempts, Instant nextAttemptAt,
            String lastErrorCode, String lastError, String txHash, Long blockNumber, Boolean applied, Instant createdAt,
            Instant updatedAt) {
        this(id, kind, businessKey, digestHex, requestId, fromState, toState, status, attempts, nextAttemptAt,
                lastErrorCode, lastError, txHash, blockNumber, applied, createdAt, updatedAt, 0);
    }

    public LedgerMessage {
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(businessKey, "businessKey");
        Objects.requireNonNull(status, "status");
    }

    public AnchorRequest toAnchorRequest() {
        if (kind != Kind.ANCHOR) {
            throw new IllegalStateException("Message " + id + " is not an anchor");
        }
        return new AnchorRequest(BusinessKey.of(businessKey), Digest.ofHex(digestHex));
    }

    public StateChangeRequest toStateChangeRequest() {
        if (kind != Kind.STATE_CHANGE) {
            throw new IllegalStateException("Message " + id + " is not a state change");
        }
        return new StateChangeRequest(BusinessKey.of(businessKey), RequestId.of(requestId), fromState, toState);
    }

    /** Idempotency key of an anchor: the same key and hash is the same fact. */
    public static String dedupKey(AnchorRequest request) {
        return "ANCHOR|" + request.businessKey().value() + "|" + request.hash().toHex();
    }

    /** Idempotency key of a state change: the request id, scoped to the business key like on chain. */
    public static String dedupKey(StateChangeRequest request) {
        return "STATE|" + request.businessKey().value() + "|" + request.requestId().value();
    }

    /** True when this stored state change is the same transition as {@code request}. */
    public boolean sameTransition(StateChangeRequest request) {
        return kind == Kind.STATE_CHANGE && fromState == request.from() && toState == request.to();
    }
}
