package io.github.yitingzhiqi.trustscf.scf.outbox;

import io.github.yitingzhiqi.trustscf.ledger.api.AnchorRequest;
import io.github.yitingzhiqi.trustscf.ledger.api.LedgerUnavailableException;
import io.github.yitingzhiqi.trustscf.ledger.api.StateChangeRequest;

/**
 * Hands an event to the ledger service's accept API (T102). The ledger stores it in its own
 * message table and takes it to the chain, so "accepted" does not mean "on chain yet".
 */
public interface LedgerClient {

    /**
     * @return the ledger's message id for this request (the same id again for a duplicate)
     * @throws LedgerRejectedException the ledger refused the request for a business reason; final
     * @throws LedgerUnavailableException the ledger could not be reached or failed; retry later
     */
    long submitStateChange(StateChangeRequest request);

    /** Same acceptance and error handling as {@link #submitStateChange}, deduplicated by business key and hash. */
    long submitAnchor(AnchorRequest request);
}
