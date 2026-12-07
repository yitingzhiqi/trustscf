package io.github.yitingzhiqi.trustscf.spike.ledger.api;

import java.util.Objects;

/** Result of {@link LedgerService#anchorHash}; {@code created()} is false for an idempotent replay. */
public record AnchorReceipt(BusinessKey businessKey, Digest hash, TxReceipt tx) {
    public AnchorReceipt {
        Objects.requireNonNull(businessKey, "businessKey");
        Objects.requireNonNull(hash, "hash");
        Objects.requireNonNull(tx, "tx");
    }

    public boolean created() {
        return tx.applied();
    }
}
