package io.github.yitingzhiqi.trustscf.spike.ledger.api;

/** The chain could not be reached or did not answer in time. Retryable: every write is idempotent. */
public class LedgerUnavailableException extends LedgerException {
    private static final long serialVersionUID = 1L;

    public LedgerUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }

    @Override
    public boolean isRetryable() {
        return true;
    }
}
