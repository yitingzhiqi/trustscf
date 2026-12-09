package io.github.yitingzhiqi.trustscf.spike.ledger.api;

/** The on-chain state is not the expected {@code from} state: someone else changed it first. */
public class StateMismatchException extends LedgerException {
    private static final long serialVersionUID = 1L;

    public StateMismatchException(BusinessKey key, ReceivableState expected, ReceivableState actual) {
        super("State of " + key + " is " + actual + ", expected " + expected);
    }

    public StateMismatchException(BusinessKey key, ReceivableState expected) {
        super("State of " + key + " is not " + expected);
    }
}
