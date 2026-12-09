package io.github.yitingzhiqi.trustscf.spike.ledger.api;

/** Base type of every ledger failure. Subclasses tell the caller whether a retry makes sense. */
public class LedgerException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    public LedgerException(String message) {
        super(message);
    }

    public LedgerException(String message, Throwable cause) {
        super(message, cause);
    }

    /** True when the same request may succeed later. Only {@link LedgerUnavailableException} says yes. */
    public boolean isRetryable() {
        return false;
    }
}
