package io.github.yitingzhiqi.trustscf.spike.ledger.api;

import java.util.Objects;
import java.util.Optional;

/** Outcome of {@link LedgerService#verifyHash}. {@code onChain} is empty when nothing is anchored. */
public record VerifyResult(Status status, Optional<Digest> onChain) {

    public enum Status {
        /** The given hash equals the anchored one: the document is untampered. */
        MATCH,
        /** A different hash is anchored: the document was changed after anchoring. */
        MISMATCH,
        /** Nothing is anchored under this key. */
        NOT_ANCHORED
    }

    public VerifyResult {
        Objects.requireNonNull(status, "status");
        Objects.requireNonNull(onChain, "onChain");
        if ((status == Status.NOT_ANCHORED) != onChain.isEmpty()) {
            throw new IllegalArgumentException("onChain must be empty exactly when status is NOT_ANCHORED");
        }
    }

    public static VerifyResult compare(Digest given, Optional<Digest> onChain) {
        if (onChain.isEmpty()) {
            return new VerifyResult(Status.NOT_ANCHORED, onChain);
        }
        return new VerifyResult(onChain.get().equals(given) ? Status.MATCH : Status.MISMATCH, onChain);
    }

    public boolean matches() {
        return status == Status.MATCH;
    }
}
