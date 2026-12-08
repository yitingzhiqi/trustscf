package io.github.yitingzhiqi.trustscf.spike.ledger.api;

import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Stable id of one state-change request, typically the id of the caller's message-table row.
 * Retries of the same request must reuse it; a new business decision gets a new id. The chain
 * remembers every applied id per business key, so a late retry is a no-op even after the state
 * moved on and came back. Readable on chain like {@link BusinessKey}: generated ids only.
 */
public record RequestId(String value) {

    public static final int MAX_LENGTH = 128;
    private static final Pattern ALLOWED = Pattern.compile("[A-Za-z0-9][A-Za-z0-9:._-]*");

    public RequestId {
        Objects.requireNonNull(value, "request id");
        if (value.length() > MAX_LENGTH || !ALLOWED.matcher(value).matches()) {
            throw new IllegalArgumentException(
                    "Request id must match " + ALLOWED.pattern() + " and be at most " + MAX_LENGTH + " characters");
        }
    }

    public static RequestId of(String value) {
        return new RequestId(value);
    }

    public static RequestId random() {
        return new RequestId(UUID.randomUUID().toString());
    }

    @Override
    public String toString() {
        return value;
    }
}
