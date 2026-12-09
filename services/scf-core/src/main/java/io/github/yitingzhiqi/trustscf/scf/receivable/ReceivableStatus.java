package io.github.yitingzhiqi.trustscf.scf.receivable;

import io.github.yitingzhiqi.trustscf.ledger.api.ReceivableState;
import java.util.EnumSet;
import java.util.Set;

/**
 * Receivable lifecycle in scf-core. The transition table is the same as the ledger contract's
 * ({@link ReceivableState#allowedNext()}), and a unit test pins that: scf-core must never commit a
 * change that the chain would refuse, or the outbox row could never be delivered.
 *
 * <ul>
 *   <li>CREATED → CONFIRMED (the debtor confirms the debt, 确权) or CANCELLED</li>
 *   <li>CONFIRMED → FINANCING_REQUESTED, SETTLED (paid without financing) or CANCELLED</li>
 *   <li>FINANCING_REQUESTED → FINANCED, or back to CONFIRMED when the request is rejected</li>
 *   <li>FINANCED → SETTLED; SETTLED and CANCELLED are final</li>
 * </ul>
 *
 * T105 drives CREATED, CONFIRMED and CANCELLED; the financing transitions are used by T106.
 */
public enum ReceivableStatus {
    CREATED(ReceivableState.CREATED),
    CONFIRMED(ReceivableState.CONFIRMED),
    FINANCING_REQUESTED(ReceivableState.FINANCING_REQUESTED),
    FINANCED(ReceivableState.FINANCED),
    SETTLED(ReceivableState.SETTLED),
    CANCELLED(ReceivableState.CANCELLED);

    private final ReceivableState ledgerState;

    ReceivableStatus(ReceivableState ledgerState) {
        this.ledgerState = ledgerState;
    }

    /** The state as the ledger contract names it. */
    public ReceivableState ledgerState() {
        return ledgerState;
    }

    public Set<ReceivableStatus> allowedNext() {
        return switch (this) {
            case CREATED -> EnumSet.of(CONFIRMED, CANCELLED);
            case CONFIRMED -> EnumSet.of(FINANCING_REQUESTED, SETTLED, CANCELLED);
            // Back to CONFIRMED: the financing request was rejected.
            case FINANCING_REQUESTED -> EnumSet.of(FINANCED, CONFIRMED);
            case FINANCED -> EnumSet.of(SETTLED);
            case SETTLED, CANCELLED -> EnumSet.noneOf(ReceivableStatus.class);
        };
    }

    public boolean canTransitionTo(ReceivableStatus next) {
        return allowedNext().contains(next);
    }

    public boolean isFinal() {
        return allowedNext().isEmpty();
    }
}
