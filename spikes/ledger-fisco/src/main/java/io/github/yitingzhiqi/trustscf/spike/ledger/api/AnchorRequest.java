package io.github.yitingzhiqi.trustscf.spike.ledger.api;

import java.util.Objects;

/** Anchor {@code hash} under {@code businessKey}. A new document version needs a new key. */
public record AnchorRequest(BusinessKey businessKey, Digest hash) {
    public AnchorRequest {
        Objects.requireNonNull(businessKey, "businessKey");
        Objects.requireNonNull(hash, "hash");
    }
}
