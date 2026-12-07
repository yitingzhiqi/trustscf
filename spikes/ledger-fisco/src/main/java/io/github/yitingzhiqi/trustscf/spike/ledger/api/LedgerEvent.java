package io.github.yitingzhiqi.trustscf.spike.ledger.api;

import java.time.Instant;
import java.util.Objects;

/**
 * One entry of a business key's on-chain history. For {@link Kind#ANCHOR} only {@code hash} is set;
 * for {@link Kind#STATE_CHANGE} only {@code from} and {@code to} are set.
 */
public record LedgerEvent(
        Kind kind,
        BusinessKey businessKey,
        Digest hash,
        ReceivableState from,
        ReceivableState to,
        long blockNumber,
        Instant timestamp) {

    public enum Kind { ANCHOR, STATE_CHANGE }

    public LedgerEvent {
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(businessKey, "businessKey");
        Objects.requireNonNull(timestamp, "timestamp");
        boolean valid = kind == Kind.ANCHOR
                ? hash != null && from == null && to == null
                : hash == null && from != null && to != null;
        if (!valid) {
            throw new IllegalArgumentException("ANCHOR carries a hash only; STATE_CHANGE carries from/to only");
        }
    }

    public static LedgerEvent anchor(BusinessKey key, Digest hash, long blockNumber, Instant timestamp) {
        return new LedgerEvent(Kind.ANCHOR, key, hash, null, null, blockNumber, timestamp);
    }

    public static LedgerEvent stateChange(
            BusinessKey key, ReceivableState from, ReceivableState to, long blockNumber, Instant timestamp) {
        return new LedgerEvent(Kind.STATE_CHANGE, key, null, from, to, blockNumber, timestamp);
    }
}
