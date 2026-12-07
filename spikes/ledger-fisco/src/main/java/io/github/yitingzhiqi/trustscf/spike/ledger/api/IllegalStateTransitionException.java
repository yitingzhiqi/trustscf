package io.github.yitingzhiqi.trustscf.spike.ledger.api;

/** The requested transition is not part of the receivable state machine. */
public class IllegalStateTransitionException extends LedgerException {
    private static final long serialVersionUID = 1L;

    public IllegalStateTransitionException(ReceivableState from, ReceivableState to) {
        super("Illegal transition " + from + " -> " + to);
    }
}
