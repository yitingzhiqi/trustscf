package io.github.yitingzhiqi.trustscf.spike.ledger.api;

import java.util.List;

/**
 * Chain-agnostic evidence ledger. The first implementation targets FISCO BCOS; Besu is optional.
 *
 * <p>Error model: {@link HashConflictException}, {@link StateMismatchException} and
 * {@link IllegalStateTransitionException} are business outcomes and must not be retried.
 * {@link LedgerUnavailableException} is transient: the caller (the ledger service's local
 * message table) retries it. Every write is idempotent, so a retry after a timeout is safe.
 */
public interface LedgerService {

    /**
     * Anchor a hash for a business key. Idempotent by (business key, hash): anchoring the same
     * pair again returns a receipt with {@code created == false}.
     *
     * @throws HashConflictException when the key is already anchored with a different hash
     */
    AnchorReceipt anchorHash(AnchorRequest request);

    /** Compare the given hash with the one recorded on chain. Read-only, never throws for "not found". */
    VerifyResult verifyHash(BusinessKey businessKey, Digest hash);

    /**
     * Record a receivable state transition as a compare-and-set on {@code request.from()}.
     * Idempotent by {@code request.requestId()}: a request id that was already applied to this key
     * returns a receipt with {@code applied == false} and changes nothing, even when the state has
     * since moved on and come back (for example after a rejected financing request).
     *
     * @throws StateMismatchException when the current on-chain state is not {@code request.from()}
     * @throws IllegalStateTransitionException when {@code from -> to} is not allowed
     * @throws RequestIdConflictException when the request id was applied with a different transition
     */
    TxReceipt recordStateChange(StateChangeRequest request);

    /** Full on-chain history for a business key, oldest first. Empty when nothing was recorded. */
    List<LedgerEvent> queryHistory(BusinessKey businessKey);
}
