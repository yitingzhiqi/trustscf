package io.github.yitingzhiqi.trustscf.spike.ledger.api;

import java.util.Objects;

/**
 * Result of a write. {@code applied == false} means the call was an idempotent replay: the ledger
 * already held this fact, nothing changed. On a real chain a replay still has its own transaction.
 */
public record TxReceipt(String txHash, long blockNumber, boolean applied) {
    public TxReceipt {
        Objects.requireNonNull(txHash, "txHash");
        if (blockNumber < 0) {
            throw new IllegalArgumentException("blockNumber must be >= 0");
        }
    }
}
