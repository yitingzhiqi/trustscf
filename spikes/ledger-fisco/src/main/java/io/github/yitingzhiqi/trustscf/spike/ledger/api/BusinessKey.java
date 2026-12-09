package io.github.yitingzhiqi.trustscf.spike.ledger.api;

import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Opaque business identifier, for example {@code RCV-2026-000123} or {@code DOC:contract-42:v2}.
 * Every consortium member can read it on chain. The narrow alphabet keeps free text such as names
 * and addresses out of keys; callers must still use generated ids, never personal data.
 */
public record BusinessKey(String value) {

    public static final int MAX_LENGTH = 128;
    private static final Pattern ALLOWED = Pattern.compile("[A-Za-z0-9][A-Za-z0-9:._-]*");

    public BusinessKey {
        Objects.requireNonNull(value, "business key");
        if (value.length() > MAX_LENGTH || !ALLOWED.matcher(value).matches()) {
            throw new IllegalArgumentException(
                    "Business key must match " + ALLOWED.pattern() + " and be at most " + MAX_LENGTH + " characters");
        }
    }

    public static BusinessKey of(String value) {
        return new BusinessKey(value);
    }

    @Override
    public String toString() {
        return value;
    }
}
