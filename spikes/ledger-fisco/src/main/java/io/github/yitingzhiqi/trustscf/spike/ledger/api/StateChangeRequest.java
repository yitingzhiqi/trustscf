package io.github.yitingzhiqi.trustscf.spike.ledger.api;

import java.util.Objects;

/** Move {@code businessKey} from {@code from} to {@code to}; {@code from} is the expected current state. */
public record StateChangeRequest(BusinessKey businessKey, ReceivableState from, ReceivableState to) {
    public StateChangeRequest {
        Objects.requireNonNull(businessKey, "businessKey");
        Objects.requireNonNull(from, "from");
        Objects.requireNonNull(to, "to");
        if (to == ReceivableState.NONE) {
            throw new IllegalArgumentException("Target state must not be NONE");
        }
    }
}
