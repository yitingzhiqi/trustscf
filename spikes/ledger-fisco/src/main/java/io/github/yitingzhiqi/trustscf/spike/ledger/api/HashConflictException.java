package io.github.yitingzhiqi.trustscf.spike.ledger.api;

/** The key is already anchored with a different hash. Not retryable: use a new key for a new version. */
public class HashConflictException extends LedgerException {
    private static final long serialVersionUID = 1L;

    public HashConflictException(BusinessKey key) {
        super("A different hash is already anchored for " + key);
    }
}
