package io.github.yitingzhiqi.trustscf.knowledge.anchor;

import io.github.yitingzhiqi.trustscf.ledger.api.AnchorRequest;
import io.github.yitingzhiqi.trustscf.ledger.api.BusinessKey;
import io.github.yitingzhiqi.trustscf.ledger.api.Digest;
import io.github.yitingzhiqi.trustscf.ledger.api.LedgerUnavailableException;
import io.github.yitingzhiqi.trustscf.ledger.api.VerifyResult;

/** What knowledge needs from the ledger service: hand over an anchor, and compare a hash with the chain. */
public interface LedgerClient {

    /**
     * Hands the anchor to the ledger, which delivers it to the chain through its own local message table.
     * Idempotent on the ledger side by (key, hash), so a resend after a timeout is safe.
     *
     * @return the ledger's message id
     * @throws LedgerRejectedException when the ledger refuses it for good (for example another hash under the key)
     * @throws LedgerUnavailableException for anything that may succeed later
     */
    long submitAnchor(AnchorRequest request);

    /**
     * Compares {@code hash} with the one anchored under {@code key}. Read-only.
     *
     * @throws LedgerUnavailableException when the ledger or the chain cannot answer
     */
    VerifyResult verify(BusinessKey key, Digest hash);
}
