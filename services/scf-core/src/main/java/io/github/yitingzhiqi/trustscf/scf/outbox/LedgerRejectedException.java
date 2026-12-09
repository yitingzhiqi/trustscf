package io.github.yitingzhiqi.trustscf.scf.outbox;

/** The ledger answered with a business error (illegal transition, request id reuse, ...): do not retry. */
public class LedgerRejectedException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final String errorCode;

    public LedgerRejectedException(String errorCode, String message) {
        super(message);
        this.errorCode = errorCode;
    }

    /** The ledger's error code, e.g. {@code LEDGER.ILLEGAL_TRANSITION}. */
    public String errorCode() {
        return errorCode;
    }
}
