package io.github.yitingzhiqi.trustscf.knowledge.anchor;

/** The ledger refused an anchor with a final error (HTTP 400, 409 or 422); resending will not help. */
public class LedgerRejectedException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final String errorCode;

    public LedgerRejectedException(String errorCode, String message) {
        super(message);
        this.errorCode = errorCode;
    }

    /** The ledger's error code, e.g. {@code LEDGER.HASH_CONFLICT}. */
    public String errorCode() {
        return errorCode;
    }
}
