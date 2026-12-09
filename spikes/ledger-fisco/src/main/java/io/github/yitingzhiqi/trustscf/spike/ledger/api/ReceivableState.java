package io.github.yitingzhiqi.trustscf.spike.ledger.api;

import java.util.EnumSet;
import java.util.Set;

/**
 * Receivable lifecycle as recorded on chain. Codes are part of the contract ABI
 * ({@code contracts/ledger/TrustLedger.sol}); never renumber them.
 * The transition table mirrors {@code TrustLedger.isAllowed}; a unit test pins it.
 */
public enum ReceivableState {
    NONE(0),
    CREATED(1),
    CONFIRMED(2),
    FINANCING_REQUESTED(3),
    FINANCED(4),
    SETTLED(5),
    CANCELLED(6);

    private final int code;

    ReceivableState(int code) {
        this.code = code;
    }

    public int code() {
        return code;
    }

    public static ReceivableState fromCode(int code) {
        for (ReceivableState s : values()) {
            if (s.code == code) {
                return s;
            }
        }
        throw new IllegalArgumentException("Unknown receivable state code " + code);
    }

    public Set<ReceivableState> allowedNext() {
        return switch (this) {
            case NONE -> EnumSet.of(CREATED);
            case CREATED -> EnumSet.of(CONFIRMED, CANCELLED);
            case CONFIRMED -> EnumSet.of(FINANCING_REQUESTED, SETTLED, CANCELLED);
            // Back to CONFIRMED means the financing request was rejected.
            case FINANCING_REQUESTED -> EnumSet.of(FINANCED, CONFIRMED);
            case FINANCED -> EnumSet.of(SETTLED);
            case SETTLED, CANCELLED -> EnumSet.noneOf(ReceivableState.class);
        };
    }

    public boolean canTransitionTo(ReceivableState next) {
        return allowedNext().contains(next);
    }
}
