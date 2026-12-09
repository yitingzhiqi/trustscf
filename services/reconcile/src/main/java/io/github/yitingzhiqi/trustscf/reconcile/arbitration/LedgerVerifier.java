package io.github.yitingzhiqi.trustscf.reconcile.arbitration;

import io.github.yitingzhiqi.trustscf.ledger.api.BusinessKey;
import io.github.yitingzhiqi.trustscf.ledger.api.Digest;
import io.github.yitingzhiqi.trustscf.ledger.api.LedgerUnavailableException;
import io.github.yitingzhiqi.trustscf.ledger.api.VerifyResult;

/** The one ledger read that reconcile needs: {@code LedgerService#verifyHash} over HTTP. */
public interface LedgerVerifier {

    /** @throws LedgerUnavailableException when the ledger did not give a usable answer */
    VerifyResult verify(BusinessKey businessKey, Digest hash);
}
